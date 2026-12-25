"""CLI: python3 -m segno_connect {login,run,ctl} … (see ../README.md)."""
import argparse
import getpass
import http.server
import json
import os
import pathlib
import shlex
import sys
import threading
import urllib.request
import uuid

from .bot import Bot

DEFAULT_CONTROL = '127.0.0.1:4611'


def read_token(args):
    if os.environ.get('SEGNO_TOKEN'):
        return os.environ['SEGNO_TOKEN'].strip()
    if args.token_file and pathlib.Path(args.token_file).is_file():
        return pathlib.Path(args.token_file).read_text().strip()
    sys.exit('no token: set SEGNO_TOKEN, or --token-file / SEGNO_TOKEN_FILE (made by `login`)')


def install_id(args):
    """One installId per token file (kept next to it), else a new one per run."""
    if not args.token_file:
        return str(uuid.uuid4())
    p = pathlib.Path(args.token_file + '.install')
    if not p.is_file():
        p.write_text(str(uuid.uuid4()))
    return p.read_text().strip()


def do(bot, words):
    """One control line (REPL, `ctl`, the control port) as a JSON-able result."""
    if not words:
        return bot.status()
    cmd, rest = words[0], words[1:]
    ids = lambda: rest[1:] if len(rest) > 1 else []
    if cmd == 'status':
        return bot.status()
    if cmd == 'play':
        return str(bot.play(here=rest[:1] == ['here']))
    if cmd in ('pause', 'next', 'previous'):
        return str(getattr(bot, cmd)())
    if cmd == 'seek':
        return str(bot.seek(int(float(rest[0]) * 1000)))
    if cmd == 'jump':
        return str(bot.jump(int(rest[0])))
    if cmd == 'load':
        kind, here = rest[0], 'here' in rest
        rest = [w for w in rest if w != 'here']
        key = {'album': 'albumId', 'playlist': 'playlistId', 'station': 'stationId'}.get(kind)
        if key:
            return repr(bot.load(here=here, **{key: rest[1]}))
        if kind == 'songs':
            return repr(bot.load(here=here, songIds=ids()))
        if kind == 'artist':
            return repr(bot.load(here=here, artistId=rest[1], order=rest[2] if len(rest) > 2 else 'discography',
                                 shuffle='shuffle' in rest))
        raise ValueError('load album|playlist|station|songs|artist <id…> [here]')
    if cmd == 'new':
        return repr(bot.send('new'))
    if cmd == 'switch':
        return repr(bot.send('switch', queueId=rest[0]))
    if cmd == 'skip-album':
        return repr(bot.send('skipAlbum'))
    if cmd == 'dislike':
        return repr(bot.send('dislike'))
    if cmd == 'shuffle':
        return repr(bot.send('shuffle', on=rest[:1] != ['off']))
    if cmd == 'repeat':
        return repr(bot.send('repeat', mode=rest[0]))
    if cmd in ('append', 'play-next'):
        return repr(bot.edit('append' if cmd == 'append' else 'playNext', songIds=rest))
    if cmd == 'remove':
        q = bot.view().queue
        i = int(rest[0])
        return repr(bot.edit('remove', indices=[i], songIds=[q['items'][i]]))
    if cmd == 'move':
        q = bot.view().queue
        f, at = int(rest[0]), int(rest[1])
        return repr(bot.edit('move', **{'from': f, 'at': at, 'songId': q['items'][f]}))
    if cmd == 'transfer':
        return repr(bot.transfer(' '.join(rest)))
    if cmd == 'save':
        return repr(bot.save_as_playlist(' '.join(rest)))
    if cmd == 'last-result':
        cid = getattr(bot, 'last_command_id', None)
        return {'commandId': cid, 'result': bot.results.get(cid) if cid else None}
    if cmd == 'get':
        a = bot.request('GET', rest[0] if rest[0].startswith('/') else '/' + rest[0])
        return {'status': a.status, 'body': a.body}
    if cmd == 'release':
        bot.release()
        return 'released'
    if cmd == 'vanish':
        bot.vanish()
        return 'vanished'
    raise ValueError(f'unknown command {cmd!r}')


def serve(bot, addr):
    host, port = addr.rsplit(':', 1)

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers.get('Content-Length') or 0)) or b'{}')
            try:
                out, code = {'result': do(bot, body.get('words') or [])}, 200
            except Exception as e:  # noqa: BLE001 — the caller gets the error text
                out, code = {'error': f'{type(e).__name__}: {e}'}, 400
            data = json.dumps(out).encode()
            self.send_response(code)
            self.send_header('Content-Type', 'application/json')
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            data = json.dumps({'result': bot.status()}).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *a):
            pass
    server = http.server.ThreadingHTTPServer((host, int(port)), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


def main(argv=None):
    p = argparse.ArgumentParser(prog='segno_connect', description='A fake Segno Connect device for handover tests.')
    p.add_argument('--url', default=os.environ.get('SEGNO_URL', 'http://127.0.0.1:4599'))
    p.add_argument('--token-file', default=os.environ.get('SEGNO_TOKEN_FILE'))
    p.add_argument('--name', default=os.environ.get('SEGNO_DEVICE_NAME', 'Test device (bot)'))
    p.add_argument('--kind', default=os.environ.get('SEGNO_DEVICE_KIND', 'other'),
                   help='the Segno-Device kind: phone, tablet, laptop, desktop, car, web, other (default other)')
    sub = p.add_subparsers(dest='cmd', required=True)
    lg = sub.add_parser('login', help='sign in as a new test device and write the token file (mode 0600)')
    lg.add_argument('--user', default=os.environ.get('SEGNO_USER'))
    run = sub.add_parser('run', help='follow /events and act as a device; a REPL on stdin, optional control port')
    run.add_argument('--control', default=os.environ.get('SEGNO_CONTROL'), help=f'host:port for `ctl` (e.g. {DEFAULT_CONTROL})')
    run.add_argument('--speed', type=float, default=1.0, help='fake clock speed (1 = real time)')
    ctl = sub.add_parser('ctl', help='send one line to a running bot\'s control port')
    ctl.add_argument('--control', default=os.environ.get('SEGNO_CONTROL', DEFAULT_CONTROL))
    ctl.add_argument('words', nargs='*')
    args = p.parse_args(argv)

    if args.cmd == 'ctl':
        req = urllib.request.Request(f'http://{args.control}/', json.dumps({'words': args.words}).encode(), method='POST')
        try:
            with urllib.request.urlopen(req, timeout=20) as r:
                print(json.dumps(json.loads(r.read()), indent=1))
        except urllib.error.HTTPError as e:
            print(e.read().decode(), file=sys.stderr)
            return 1
        return 0
    if args.cmd == 'login':
        if not args.token_file:
            sys.exit('login needs --token-file (or SEGNO_TOKEN_FILE)')
        user = args.user or input('user: ')
        password = os.environ.get('SEGNO_PASSWORD') or getpass.getpass('password: ')
        bot = Bot(args.url, name=args.name, install_id=install_id(args), kind=args.kind)
        bot.login(user, password)
        fd = os.open(args.token_file, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        os.fchmod(fd, 0o600)  # also when the file was there with a wider mode
        with os.fdopen(fd, 'w') as f:
            f.write(bot.token + '\n')
        print(f'signed in as device {bot.device_id} ({args.name}); token written to {args.token_file}')
        return 0
    bot = Bot(args.url, token=read_token(args), name=args.name, speed=args.speed, install_id=install_id(args), kind=args.kind).start()
    if args.control:
        serve(bot, args.control)
        print(f'control port {args.control}', flush=True)
    try:
        if sys.stdin.isatty():
            while True:
                line = input('> ').strip()
                if line in ('quit', 'exit'):
                    break
                try:
                    print(json.dumps(do(bot, shlex.split(line)), indent=1))
                except Exception as e:  # noqa: BLE001
                    print(f'error: {e}')
        else:
            threading.Event().wait()
    except (KeyboardInterrupt, EOFError):
        pass
    finally:
        bot.close()
    return 0


if __name__ == '__main__':
    sys.exit(main())
