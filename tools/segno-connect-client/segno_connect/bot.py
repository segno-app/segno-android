"""A scriptable fake Segno Connect device (API §7.9).

It signs in (or uses a device token), follows `GET /api/v1/events`, keeps a live view like the apps' LiveStore, and acts
as a holder: `play_here` answers, the `queue.command` executor (stop, play, pause, next, previous, seek, jump, load,
items, switch, takeover), heartbeats every `renewMs` with `Segno-Lease` + `If-Match`, pause without release, the 409
answers (`version_conflict` adopts Segno's queue, `lease_lost` stops) and `Segno-Command` confirmations. Playback is a
fake clock: no audio, the position runs while playing and the bot moves to the next song at a song's end.

Everything is thread-safe; the events socket and the holder's timers run on daemon threads. Nothing here prints the
token. Example:

    bot = Bot('http://127.0.0.1:4599', token=..., name='Test device (bot)')
    bot.start()
    bot.load(albumId='al_...')          # play_here: the bot holds and plays
    bot.wait(lambda v: v.holder_id() == bot.device_id, 10, 'bot holds')
    bot.pause()                          # a local press: paused write, which ends the lease
    bot.transfer('Pixel')                # to another device, by name part or id
    bot.close()
"""
import json
import socket
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

from .ws import WebSocket, WebSocketClosed


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """A redirect is an answer, never followed: urllib would send the token on to the other host."""
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


_OPENER = urllib.request.build_opener(_NoRedirect)


def _segment(value):
    return urllib.parse.quote(str(value), safe='')

CLIENT = 'segno-connect-client/0.2'
APP_NAME = 'Segno Connect test client'
PREVIOUS_RESTART_MS = 3000
CONFIRM_AFTER_S = 0.3


class Answer:
    """One HTTP answer: [status] (0 = no answer), [body] (parsed JSON or None)."""

    def __init__(self, status, body):
        self.status, self.body = status, body if isinstance(body, dict) else {}

    outcome = property(lambda self: self.body.get('outcome'))
    code = property(lambda self: self.body.get('code'))
    ok = property(lambda self: 200 <= self.status < 300)

    def __repr__(self):
        return f'Answer({self.status} {self.outcome or self.code or ""})'.replace(' )', ')')


class LiveView:
    """The last `live.updated` / `GET /live` snapshot, plus contact state (a read-only copy for wait predicates)."""

    def __init__(self, snapshot=None, connected=False):
        self.snapshot, self.connected = snapshot or {}, connected

    queue = property(lambda self: self.snapshot.get('queue') or {})
    devices = property(lambda self: self.snapshot.get('devices') or [])
    play_target = property(lambda self: self.snapshot.get('playTarget') or {})

    def holder_id(self):
        return (self.queue.get('lease') or {}).get('deviceId')

    def holder_name(self):
        return (self.queue.get('lease') or {}).get('deviceName')

    def state(self):
        return self.queue.get('state')

    def song_id(self):
        return (self.queue.get('now') or {}).get('songId') or self.queue.get('currentSongId')

    def device(self, name_or_id):
        """The device whose id is [name_or_id] or whose name contains it (case-insensitive), or None."""
        for d in self.devices:
            if d.get('deviceId') == name_or_id:
                return d
        low = name_or_id.lower()
        return next((d for d in self.devices if low in (d.get('deviceName') or '').lower()), None)


class Bot:
    def __init__(self, url, token=None, name='Test device (bot)', platform='test', device_id=None, speed=1.0, log=None,
                 install_id=None, model='Python', kind='other'):
        self.base = url.rstrip('/')
        self.install_id = install_id or str(uuid.uuid4())
        self.model = model
        self.kind = kind           # how Segno shows it: phone, tablet, laptop, desktop, car, web, other
        self.token = token
        self.name, self.platform = name, platform
        self.device_id = device_id
        self.speed = speed
        self._log = log or (lambda line: print(f'[{name}] {line}', flush=True))
        self._view_lock = threading.Condition()
        self._snapshot, self._connected = {}, False
        self.results = {}          # commandId -> {'done': bool, 'reason': ...} (command.done / command.failed)
        self.userdata = []         # userdata.updated payloads, oldest first
        self.commands = []         # queue.command payloads received, oldest first
        self._lock = threading.RLock()   # the holder state
        self._held = None          # dict(queue_id, lease_id, renew_ms, version, items, repeat)
        self._index, self._anchor_pos, self._anchor_t, self._playing = 0, 0, time.monotonic(), False
        self._pending = None       # commandId the next write confirms
        self._hb_gen = 0
        self._durations = {}
        self._stop = threading.Event()
        self._vanished = False
        self._ws = None
        self._last_id = None
        self._heartbeat_ms = 25000

    # ---- HTTP ----

    def request(self, method, path, body=None, headers=None, auth=True, timeout=15):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + '/api/v1' + path, data=data, method=method)
        req.add_header('Content-Type', 'application/json')
        for k, v in self._identity().items():
            req.add_header(k, v)
        if auth and self.token:
            req.add_header('Authorization', 'Bearer ' + self.token)
        for k, v in (headers or {}).items():
            req.add_header(k, v)
        try:
            with _OPENER.open(req, timeout=timeout) as r:
                status, raw = r.status, r.read()
        except urllib.error.HTTPError as e:
            status, raw = e.code, e.read()
        except (urllib.error.URLError, OSError) as e:
            self._log(f'{method} {path}: no answer ({type(e).__name__})')
            return Answer(0, None)
        try:
            parsed = json.loads(raw) if raw else None
        except ValueError:
            parsed = None
        return Answer(status, parsed)

    def _identity(self):
        """`Segno-Device` (api-v1 §7.9.17, every authenticated request, the events upgrade and the sign-in).
        `player=1`: the bot plays and carries out routed commands."""
        app, version = CLIENT.split('/')
        pairs = {'installId': self.install_id, 'name': self.name, 'platform': self.platform, 'model': self.model,
                 'app': app, 'appName': APP_NAME, 'appVersion': version, 'kind': self.kind or 'other', 'player': 1}
        value = '; '.join(f'{k}={urllib.parse.quote(str(v), safe="")}' for k, v in pairs.items() if v)
        return {'Segno-Device': value}

    def login(self, user, password):
        """Signs in as a new device (or [device_id]); keeps the token (never logged). Returns the Answer. The body's
        device is its id only; the rest is in `Segno-Device` (§3.1)."""
        self.device_id = self.device_id or str(uuid.uuid4())
        a = self.request('POST', '/auth/login', {'username': user, 'password': password, 'device': {
            'id': self.device_id}}, auth=False)
        if not a.ok:
            raise RuntimeError(f'login failed: {a.status} {a.code or ""}'.strip())
        self.token = a.body['token']
        self.device_id = (a.body.get('device') or {}).get('id', self.device_id)
        return a

    def whoami(self):
        """Reads this device's id from `GET /devices` (token mode) and renames it to [name] when it differs."""
        a = self.request('GET', '/me')
        d = (a.body.get('device') or {}) if a.ok else {}
        if not d:
            devices = self.request('GET', '/devices').body.get('devices') or []
            d = next((x for x in devices if x.get('current')), {})
        self.device_id = d.get('id') or self.device_id
        if d and d.get('name') != self.name:
            self.request('PATCH', '/devices/me', {'name': self.name})
        return self.device_id

    # ---- life cycle ----

    def start(self):
        if not self.token:
            raise RuntimeError('no token: call login() or pass token=')
        if not self.device_id:
            self.whoami()
        self.refresh()
        threading.Thread(target=self._events, name='segno-events', daemon=True).start()
        threading.Thread(target=self._ticker, name='segno-clock', daemon=True).start()
        return self

    def close(self, release=False, logout=False):
        """Ends the bot: optionally releases a held lease, closes the socket (the device goes offline)."""
        if release:
            self.release()
        self._stop.set()
        with self._lock:
            self._hb_gen += 1
        if self._ws:
            self._ws.close()
        if logout:
            self.request('POST', '/auth/logout')

    def vanish(self):
        """A device that disappears: no release, no more writes, the TCP connection just drops (lease runs out)."""
        with self._lock:
            self._vanished = True
            self._hb_gen += 1
        self._stop.set()
        if self._ws:
            self._ws.abort()
        self._log('vanished (no release)')

    # ---- the live view ----

    def view(self):
        with self._view_lock:
            return LiveView(self._snapshot, self._connected)

    def refresh(self):
        a = self.request('GET', '/live')
        if a.ok:
            self._set_snapshot(a.body)
        return a

    def wait(self, predicate, timeout=20, what='condition'):
        """Blocks until predicate(LiveView) is true; AssertionError naming [what] after [timeout] seconds."""
        end = time.monotonic() + timeout
        with self._view_lock:
            while True:
                if predicate(LiveView(self._snapshot, self._connected)):
                    return LiveView(self._snapshot, self._connected)
                left = end - time.monotonic()
                if left <= 0:
                    raise AssertionError(f'timed out after {timeout}s waiting for {what}')
                self._view_lock.wait(min(left, 0.5))

    def _set_snapshot(self, snap):
        with self._view_lock:
            self._snapshot = snap or {}
            self._view_lock.notify_all()
        q = (snap or {}).get('queue') or {}
        with self._lock:
            h = self._held
            if h and q.get('id') == h['queue_id']:
                h['repeat'] = q.get('repeat') or h.get('repeat')
            if h and not h['lease_id']:
                # Paused here (§7.9.4): follow the place Segno applied; let go when another queue is live or another
                # device holds this one.
                holder = (q.get('lease') or {}).get('deviceId')
                if q.get('id') != h['queue_id'] or (holder and holder != self.device_id):
                    self._end('another device or queue took over while paused')
                elif not holder:
                    h['version'], h['items'] = q.get('version', h['version']), q.get('items') or h['items']
                    if q.get('currentIndex') is not None:
                        self._index = q['currentIndex']
                    self._set_pos(q.get('positionMs') or 0)

    # ---- status ----

    def status(self):
        v = self.view()
        with self._lock:
            h = self._held
            mine = {'holding': bool(h and h['lease_id']), 'pausedHere': bool(h and not h['lease_id']),
                    'playing': self._playing and bool(h), 'queueId': h and h['queue_id'],
                    'index': self._index if h else None, 'songId': self._song_id() if h else None,
                    'positionMs': self.position_ms() if h else None, 'version': h and h['version'],
                    'itemCount': len(h['items']) if h else None,
                    # the routed commands it got, oldest first: action and the sending device's id (None: Segno's own)
                    'received': [{'action': c.get('action'), 'from': (c.get('from') or {}).get('deviceId')} for c in self.commands]}
        return {'device': {'id': self.device_id, 'name': self.name}, 'connected': v.connected, 'bot': mine,
                'live': {'queueId': v.snapshot.get('liveQueueId'), 'name': v.queue.get('name'), 'state': v.state(),
                         'index': v.queue.get('currentIndex'), 'songId': v.song_id(), 'version': v.queue.get('version'),
                         'holder': v.holder_name(), 'playTarget': v.play_target, 'station': v.queue.get('station'),
                         'resumeWindowEndsAt': v.snapshot.get('resumeWindowEndsAt'),
                         'devices': [{k: d.get(k) for k in ('deviceName', 'deviceId', 'platform', 'online', 'isHolder')}
                                     for d in v.devices]}}

    # ---- sending: commands, edits, transfer (§2.5–§2.7) ----

    def send(self, action, **fields):
        """`POST /live/command {action, ...}` as this device; a `play_here` answer makes the bot play."""
        return self._post('/live/command', dict(action=action, **fields))

    def edit(self, op, **fields):
        return self._post('/live/edit', dict(op=op, **fields))

    def transfer(self, to):
        """To a device by id or name part; 'here' (or this bot's id) is Play here."""
        if to in ('here', 'me', self.device_id):
            device_id = self.device_id
        else:
            d = self.view().device(to) or self.refresh() and self.view().device(to)
            if not d:
                raise ValueError(f'no device matching {to!r}')
            device_id = d['deviceId']
        return self._post('/live/transfer', {'toDeviceId': device_id})

    def save_as_playlist(self, name):
        return self.request('POST', '/live/save-as-playlist', {'name': name})

    def load(self, here=False, **what):
        """`load` with albumId | playlistId | songIds | artistId (+order, shuffle) | stationId, and index."""
        if here:
            what['target'] = 'here'
        return self.send('load', **what)

    def _post(self, path, body):
        body.setdefault('commandId', str(uuid.uuid4()))
        self.last_command_id = body['commandId']
        a = self.request('POST', path, body)
        label = body.get('action') or body.get('op') or 'transfer'
        self._log(f'{path} {label} {body["commandId"][:8]} -> {a.status} {a.outcome or a.code or ""}')
        if a.ok and a.outcome == 'play_here':
            q = a.body.get('queue') or {}
            with self._lock:
                if self._held and self._held['lease_id'] and self._held['queue_id'] == q.get('id'):
                    self._adopt_lease(a.body.get('lease') or {})
                    self._play_local(None)
                else:   # a start, or the paused queue's resume with a fresh lease at Segno's place
                    self._start(q.get('id'), a.body.get('lease') or {}, known=q)
        return a

    # ---- the controls an app offers: local while holding, else a command to Segno ----

    def _leased(self):
        """Holds a lease: presses act here. Paused here there is none; presses are commands (§7.9.4)."""
        return bool(self._held and self._held['lease_id'])

    def play(self, here=False):
        with self._lock:
            if self._leased() and not here:
                if not self._play_local(None):
                    return self.send('play')
                return 'local'
        return self.send('play', **({'target': 'here'} if here else {}))

    def pause(self):
        with self._lock:
            if self._leased():
                self._pause_local(None)
                return 'local'
        return self.send('pause')

    def next(self):
        with self._lock:
            if self._leased():
                self._next_local(None)
                return 'local'
        return self.send('next')

    def previous(self):
        with self._lock:
            if self._leased():
                self._previous_local(None)
                return 'local'
        return self.send('previous')

    def seek(self, position_ms):
        with self._lock:
            if self._leased():
                self._seek_local(position_ms, None)
                return 'local'
        return self.send('seek', positionMs=int(position_ms))

    def jump(self, index, song_id=None):
        with self._lock:
            if self._leased():
                self._jump_local(index, 0, None)
                return 'local'
        return self.send('jump', index=index, **({'songId': song_id} if song_id else {}))

    def release(self, finished=False):
        """`{state: stopped, release: true}`: the lease is gone (quit, sign-out, end of queue)."""
        with self._lock:
            if not self._held:
                return None
            if not self._held['lease_id']:   # paused: nothing to release
                self._end('released')
                return None
            body = {'kind': 'state', 'state': 'stopped', 'release': True}
            if finished:
                body['finished'] = True
            self._hb_gen += 1
            self._write(body)
            self._end('finished' if finished else 'released')

    # ---- the fake player ----

    def position_ms(self):
        with self._lock:
            pos = self._anchor_pos
            if self._playing:
                pos += int((time.monotonic() - self._anchor_t) * 1000 * self.speed)
            dur = self._duration(self._song_id())
            return min(pos, dur) if dur else pos

    def _set_pos(self, pos):
        self._anchor_pos, self._anchor_t = max(0, int(pos)), time.monotonic()

    def _song_id(self):
        h = self._held
        if not h or not h['items']:
            return None
        return h['items'][min(self._index, len(h['items']) - 1)]

    def _duration(self, song_id):
        if not song_id:
            return 0
        if song_id not in self._durations:
            a = self.request('GET', '/songs/' + urllib.parse.quote(song_id))
            self._durations[song_id] = int(a.body.get('durationMs') or a.body.get('duration', 0) * 1000 or 0) if a.ok else 0
        return self._durations[song_id]

    def _ticker(self):
        """Auto-advance at a song's end (repeat one / all honoured), release with `finished` after the last."""
        while not self._stop.wait(0.25):
            with self._lock:
                h = self._held
                if not h or not self._playing or self._vanished:
                    continue
                dur = self._duration(self._song_id())
                if not dur or self.position_ms() < dur:
                    continue
                repeat, last = h.get('repeat') or 'off', self._index >= len(h['items']) - 1
                if repeat == 'one':
                    self._set_pos(0)
                    self._write(self._track_body('repeat'))
                elif not last or repeat == 'all':
                    self._index = 0 if last else self._index + 1
                    self._set_pos(0)
                    self._write(self._track_body('auto'))
                else:
                    self._log('end of queue')
                    self.release(finished=True)

    # ---- holder (§2.4, §2.7, §2.8) ----

    def _start(self, queue_id, lease, index=None, position_ms=None, command_id=None, known=None):
        """The one holder start: read the queue, take the place, write `playing`, heartbeat every renewMs."""
        if not queue_id or not lease.get('leaseId'):
            self._log('start without queue or lease: ignored')
            return False
        a = self.request('GET', '/queues/' + _segment(queue_id))
        if not a.ok:
            self._log(f'start: queue {queue_id} not read ({a.status})')
            return False
        q = a.body
        items = q.get('items') or []
        at = q.get('currentIndex', 0) if index is None else index
        at = max(0, min(at, max(len(items), 1) - 1))
        if position_ms is None:
            pos = ((known or {}).get('positionMsAt') or q.get('positionMsAt') or q.get('positionMs') or 0) if index is None else 0
        else:
            pos = position_ms
        self._held = {'queue_id': queue_id, 'lease_id': lease['leaseId'], 'renew_ms': lease.get('renewMs') or 30000,
                      'version': q.get('version'), 'items': items, 'repeat': q.get('repeat')}
        self._index, self._playing = at, True
        self._set_pos(pos)
        self._log(f'holder start queue={queue_id} index={at} pos={pos} lease={lease["leaseId"][:6]}')
        self._pending = command_id
        self._write(self._state_body('playing'))
        self._heartbeat()
        return True

    def _adopt_lease(self, lease, queue_id=None):
        h = self._held
        if not h or (queue_id and queue_id != h['queue_id']):
            return
        if lease.get('leaseId'):
            h['lease_id'] = lease['leaseId']
        if lease.get('renewMs'):
            h['renew_ms'] = lease['renewMs']

    def _end(self, reason):
        self._held, self._playing, self._pending = None, False, None
        self._hb_gen += 1
        self._log(f'holder end: {reason}')

    def _stopped(self, reason):
        """`queue.command stop` or `lease_lost`: stop at once, no write."""
        if self._held:
            self._set_pos(self.position_ms())
            self._end(f'stop ({reason})')

    def _heartbeat(self):
        self._hb_gen += 1
        gen, h = self._hb_gen, self._held

        def run():
            while not self._stop.wait(h['renew_ms'] / 1000):
                with self._lock:
                    if gen != self._hb_gen or self._held is not h or not self._playing:
                        return
                    self._write(self._heartbeat_body())
        threading.Thread(target=run, name='segno-heartbeat', daemon=True).start()

    def _state_body(self, state):
        return {'kind': 'state', 'state': state, 'currentIndex': self._index, 'songId': self._song_id(),
                'positionMs': self.position_ms()}

    def _track_body(self, cause):
        """§7.6: `cause` says why the item changed (auto, next, previous, jump, repeat, resume)."""
        return {'kind': 'track', 'cause': cause, 'currentIndex': self._index, 'songId': self._song_id(),
                'positionMs': self.position_ms(), 'state': 'playing' if self._playing else 'paused'}

    def _heartbeat_body(self):
        return {'kind': 'heartbeat', 'positionMs': self.position_ms()}

    def _write(self, body, error=None):
        """`PATCH /queues/{id}/playback` with Segno-Lease, If-Match and the pending Segno-Command. Nothing without a lease
        (paused, §7.9.4)."""
        h = self._held
        if not h or self._vanished or not h['lease_id']:
            return None
        command_id, self._pending = self._pending, None
        headers = {'Segno-Lease': h['lease_id'], 'If-Match': f'"{h["version"]}"'}
        if command_id:
            headers['Segno-Command'] = command_id
            if error:
                headers['Segno-Command-Error'] = error
        a = self.request('PATCH', f'/queues/{_segment(h["queue_id"])}/playback', body, headers)
        self._log(f'write {body["kind"]}{"/" + body["state"] if "state" in body else ""} idx={self._index} '
                  f'pos={body.get("positionMs")}{" cmd=" + command_id[:8] if command_id else ""} -> {a.status} {a.code or ""}')
        if self._held is not h:
            return a
        if a.ok:
            h['version'] = a.body.get('version', h['version'])
            if body.get('state') == 'paused' and not a.body.get('lease'):
                h['lease_id'] = None   # the paused write ended the lease (BP-LEASE-03)
        elif a.status == 409 and a.code == 'lease_lost':
            self._stopped('lease_lost')
        elif a.status == 409 and a.code == 'version_conflict':
            # Segno wrote meanwhile: take its queue, never re-send ours.
            self._adopt_queue()
        elif a.status == 0 and command_id:
            self._pending = command_id
        return a

    def _adopt_queue(self, min_version=None):
        h = self._held
        a = self.request('GET', '/queues/' + _segment(h['queue_id']))
        if not a.ok:
            return False
        q = a.body
        song = self._song_id()
        h['version'], h['items'], h['repeat'] = q.get('version'), q.get('items') or [], q.get('repeat')
        if min_version and (q.get('version') or 0) < min_version:
            self._log(f'items: read v{q.get("version")} < v{min_version}')
        # Keep the current song playing: Segno's index for it (it moved with the edit).
        idx = q.get('currentIndex')
        if idx is not None and 0 <= idx < len(h['items']):
            self._index = idx
        elif song in h['items']:
            self._index = h['items'].index(song)
        return True

    # local actions (a press while holding, or a routed command carried out): each write carries [command_id]

    def _play_local(self, command_id):
        if self._playing:
            self._confirm(command_id)
            return True
        self._pending = command_id
        self._playing = True
        self._set_pos(self._anchor_pos)
        a = self._write(self._state_body('playing'))
        if not self._held:      # lease_lost
            return False
        self._heartbeat()
        return a is None or a.ok or a.status != 409

    def _pause_local(self, command_id):
        if not self._playing:
            self._confirm(command_id)
            return
        self._set_pos(self.position_ms())
        self._playing = False
        self._hb_gen += 1
        self._pending = command_id
        self._write(self._state_body('paused'))   # ends the lease (§7.9.4); resuming is a play command
        self._log('paused: no lease, waiting paused for the resume window')

    def _next_local(self, command_id):
        h = self._held
        last = self._index >= len(h['items']) - 1
        if last and (h.get('repeat') or 'off') != 'all':
            self._confirm(command_id)
            return
        self._jump_local(0 if last else self._index + 1, 0, command_id, 'next')

    def _previous_local(self, command_id):
        if self.position_ms() > PREVIOUS_RESTART_MS or self._index == 0:
            self._seek_local(0, command_id)
        else:
            self._jump_local(self._index - 1, 0, command_id, 'previous')

    def _seek_local(self, position_ms, command_id):
        self._set_pos(position_ms)
        self._pending = command_id
        self._write({'kind': 'seek', 'positionMs': self.position_ms()})

    def _jump_local(self, index, position_ms, command_id, cause='jump'):
        h = self._held
        self._index = max(0, min(index, len(h['items']) - 1))
        self._set_pos(position_ms)
        self._pending = command_id
        self._write(self._track_body(cause))

    def _confirm(self, command_id):
        """Nothing changed: confirm on a heartbeat shortly after (§2.9)."""
        if not command_id:
            return
        self._pending = command_id

        def later():
            time.sleep(CONFIRM_AFTER_S)
            with self._lock:
                if self._pending == command_id:
                    self._write(self._heartbeat_body())
        threading.Thread(target=later, daemon=True).start()

    # ---- the executor (§2.8) ----

    def _command(self, d, server_time_ms):
        action, cid, qid = d.get('action'), d.get('commandId'), d.get('queueId')
        args, lease = d.get('args') or {}, d.get('lease')
        expires = _epoch_ms(d.get('expiresAt'))
        frm = (d.get('from') or {}).get('deviceName', '?')
        self.commands.append(d)
        if expires and server_time_ms and expires < server_time_ms:
            self._log(f'command {action} {cid[:8]}: expired, skipped')
            return
        self._log(f'command {action} {cid[:8]} from {frm} queue={qid}')
        with self._lock:
            # Paused here the bot holds no lease (§7.9.4): a routed play brings a fresh one and starts at Segno's place.
            paused_here = bool(self._held and not self._held['lease_id'])
            if lease:
                self._adopt_lease(lease, qid)
            h = self._held
            if h and action not in ('items', 'load', 'switch') and d.get('version') and (h['version'] or 0) < d['version']:
                h['version'] = d['version']
            if action == 'stop':
                self._stopped(args.get('reason') or d.get('reason') or 'stop')
            elif action == 'play':
                if h and h['queue_id'] == qid and lease and paused_here:
                    self._start(qid, lease, command_id=cid)
                elif h and h['queue_id'] == qid:
                    self._play_local(cid)
                elif lease and qid:
                    self._start(qid, lease, command_id=cid)
                else:
                    self._log('play without a lease for a queue not held here: ignored')
            elif not h and action in ('pause', 'next', 'previous', 'seek', 'jump', 'items'):
                self._log(f'{action}: not holding, ignored')
            elif action == 'pause':
                self._pause_local(cid)
            elif action == 'next':
                self._next_local(cid)
            elif action == 'previous':
                self._previous_local(cid)
            elif action == 'seek':
                self._seek_local(args.get('positionMs') or 0, cid)
            elif action == 'jump':
                self._jump_local(args.get('index') or 0, args.get('positionMs') or 0, cid)
            elif action == 'items':
                # A notice (§7.9.9): read the list, nothing to confirm.
                self._adopt_queue(d.get('version'))
            elif action in ('load', 'switch'):
                if qid and lease:
                    self._start(qid, lease, args.get('index') or 0, args.get('positionMs') or 0, cid)
                elif h and (qid is None or qid == h['queue_id']):
                    self._start(h['queue_id'], {'leaseId': h['lease_id'], 'renewMs': h['renew_ms']},
                                args.get('index') or 0, args.get('positionMs') or 0, cid)
                else:
                    self._log(f'{action} without a lease for a queue not held here: ignored')
            elif action == 'takeover':
                pb = d.get('playback') or {}
                if not qid or not lease:
                    self._log('takeover without queue or lease: ignored')
                else:
                    self._start(qid, lease, pb.get('currentIndex'), pb.get('positionMs'), cid)
            else:
                self._log(f'unknown command {action}: ignored')

    # ---- the events socket (§2.3, §11.1) ----

    def _events(self):
        backoff = 1.0
        ws_base = 'ws' + self.base[4:] if self.base.startswith('http') else self.base
        while not self._stop.is_set():
            url = ws_base + '/api/v1/events' + (f'?since={self._last_id}' if self._last_id is not None else '')
            try:
                self._ws = WebSocket(url, {'Authorization': 'Bearer ' + self.token, **self._identity()})
            except (OSError, WebSocketClosed) as e:
                self._log(f'events: {type(e).__name__} {e}' if isinstance(e, WebSocketClosed) else f'events: {type(e).__name__}')
                self._stop.wait(backoff)
                backoff = min(backoff * 2, 10)
                continue
            backoff = 1.0
            self._log(f'events open since={self._last_id}')
            with self._view_lock:
                self._connected = True
                self._view_lock.notify_all()
            self.refresh()
            try:
                while not self._stop.is_set():
                    self._frame(self._ws.recv(timeout=2 * self._heartbeat_ms / 1000))
            except (WebSocketClosed, OSError, socket.timeout) as e:
                if not self._stop.is_set():
                    self._log(f'events drop: {type(e).__name__} {e}'.strip())
            finally:
                with self._view_lock:
                    self._connected = False
                    self._view_lock.notify_all()
                self._ws.close()
            self._stop.wait(1)

    def _frame(self, text):
        try:
            env = json.loads(text)
        except ValueError:
            return
        if isinstance(env.get('id'), int):
            self._last_id = max(self._last_id or 0, env['id'])
        typ, data = env.get('type'), env.get('data') or {}
        server_time = _epoch_ms(env.get('serverTime') or env.get('at'))
        if typ == 'hello':
            self._heartbeat_ms = data.get('heartbeatMs') or self._heartbeat_ms
        elif typ == 'resync':
            self.refresh()
        elif typ == 'live.updated':
            self._set_snapshot(data)
        elif typ == 'queue.command':
            self._command(data, server_time)
        elif typ in ('command.done', 'command.failed'):
            with self._view_lock:
                self.results[data.get('commandId')] = {'done': typ == 'command.done', 'reason': data.get('reason'),
                                                       'by': (data.get('by') or {}).get('deviceName')}
                self._view_lock.notify_all()
        elif typ == 'userdata.updated':
            with self._view_lock:
                self.userdata.append(data)
                self._view_lock.notify_all()

    def wait_result(self, command_id, timeout=15):
        """The command.done / command.failed of a command this bot sent."""
        end = time.monotonic() + timeout
        with self._view_lock:
            while command_id not in self.results:
                left = end - time.monotonic()
                if left <= 0:
                    raise AssertionError(f'no command result for {command_id[:8]} after {timeout}s')
                self._view_lock.wait(left)
            return self.results[command_id]


def _epoch_ms(text):
    if not text:
        return None
    try:
        from datetime import datetime
        return int(datetime.fromisoformat(text.replace('Z', '+00:00')).timestamp() * 1000)
    except ValueError:
        return None
