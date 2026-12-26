# Segno Connect test client

A fake Segno Connect device in Python 3 (standard library only, no pip): it signs in, follows `GET /api/v1/events`,
keeps a live view like the apps' LiveStore and acts as a player without audio. Made for handover tests of Segno for Android,
Segno for Mac and Segno itself. The contract is Segno's
[API](https://github.com/segno-app/segno/blob/v0.42.0/docs/api/api-v1.md), §7.9.

**Never run it against the owner's Segno in automation.** Use a local Segno built from Segno main (below) or QA-Segno.
It shows in everyone's device list while online (platform `test`, a player); always end it (`quit`, Ctrl-C,
`close()`), which closes its socket so it drops out as offline.

## What it does

- Sends `Segno-Device: installId=…; name=…; platform=test; model=Python; app=segno-connect-client; appName=Segno%20Connect%20test%20client; appVersion=0.2; kind=other; player=1`
  (`--kind`) on every request, the events upgrade and the sign-in, whose body names only `device.id` (api-v1 §3.1,
  §7.9.17).
- Follows `/events` with `since` on reconnects; `live.updated`, `resync`, `command.done/failed`, `userdata.updated`.
- As a holder: takes `play_here` answers, carries out `queue.command` (stop, play, pause, next, previous, seek, jump,
  load, switch, takeover), confirms with `Segno-Command` on the write it causes, heartbeats every `renewMs` with
  `Segno-Lease` + `If-Match`, says why the item changed on every `track` write (`cause`: auto, repeat, next, previous,
  jump; §7.6), reads the list on `items` (a notice, nothing to confirm), adopts Segno's queue on `409 version_conflict`,
  stops on `lease_lost`, skips expired replays.
- A pause ends the lease (§7.9.4): the bot keeps the queue paused here, writes nothing, follows the place Segno applies
  and lets go when another device or queue takes over. Its presses are commands then; a routed `play` (or a `play_here`
  answer) with a fresh lease plays on. `status` shows it as `pausedHere` (not `holding`).
- Fake clock playback: the position runs while playing (`--speed`), the bot moves to the next song at a song's end
  (repeat one/all honoured) and releases with `finished` after the last.
- Sends commands, edits, transfers and save-as-playlist as this device; while it holds, play/pause/next/previous/seek/
  jump are local presses (writes), as in the apps.

## CLI

```bash
cd tools/segno-connect-client
python3 -m segno_connect --url http://127.0.0.1:4599 --token-file ~/.segno-bot-token login   # asks user + password
python3 -m segno_connect --token-file ~/.segno-bot-token run --control 127.0.0.1:4611        # REPL on stdin
python3 -m segno_connect ctl status                                                          # from another shell
python3 -m segno_connect ctl transfer Pixel
```

Environment instead of flags: `SEGNO_URL`, `SEGNO_TOKEN` or `SEGNO_TOKEN_FILE`, `SEGNO_DEVICE_NAME` (default
"Test device (bot)"), `SEGNO_DEVICE_KIND` (default `other`), `SEGNO_CONTROL`, `SEGNO_USER`/`SEGNO_PASSWORD` for `login`. The token file is written with mode
0600 and never printed; an `<token-file>.install` keeps the installId.

Lines (REPL, `ctl`, the control port's `POST {"words": [...]}`; `GET /` is the status):

| line | does |
|---|---|
| `status` | the bot (holding, playing, index, position, the routed commands it received) and its live view (holder, play target, devices) |
| `play [here]`, `pause`, `next`, `previous`, `seek <s>`, `jump <i>` | local while holding a lease, else a command |
| `load album\|playlist\|station <id> [here]`, `load songs <ids…>`, `load artist <id> [order] [shuffle]` | `load` |
| `new`, `switch <queueId>`, `skip-album`, `dislike`, `shuffle on\|off`, `repeat off\|all\|one` | commands |
| `append <ids…>`, `play-next <ids…>`, `remove <i>`, `move <from> <at>` | edits (guards filled from the live view) |
| `transfer <name part\|id\|here>`, `save <name>` | output menu, save as playlist |
| `get <path>` | `GET /api/v1<path>` as JSON (e.g. `get /albums`) |
| `last-result` | the `command.done` / `command.failed` of the last command this bot sent (null until it arrives) |
| `release`, `vanish` | release the lease; or drop off without a release (lost device) |

## Python API

```python
from segno_connect import Bot
bot = Bot('http://127.0.0.1:4599', name='Test device (bot)')
bot.login(user, password)            # or Bot(..., token=...)
bot.start()
bot.load(albumId='al_…', here=True)  # play_here: the bot holds and plays
bot.wait(lambda v: v.holder_id() == bot.device_id, 10, 'the bot holds')
bot.pause(); bot.transfer('Pixel'); bot.status()
bot.close(release=True)
```

`bot.view()` is the live view (`queue`, `devices`, `play_target`, `holder_id()`, `device(name)`), `bot.results` the
command results, `bot.userdata` the userdata updates, `bot.commands` the routed commands it got.

## A local Segno for tests

Build Segno main into a scratch folder (never touch a Segno checkout someone works in):

```bash
mkdir -p /tmp/segno-test && cd /tmp/segno-test
git clone --depth 1 https://github.com/segno-app/segno . && go build -o segno ./cmd/segno
```

`segno.toml`: `listen = "127.0.0.1:4599"`, `data_dir`, `inbox`, one `[[library]]` with synthetic music (e.g. ffmpeg
sine FLACs of 45 s, 3 albums × 4 songs), `gain = false` and `resume_window_minutes = 1` for the Play-rule scenarios.
Start it with `SEGNO_CONFIG=segno.toml SEGNO_ADMIN_USER=… SEGNO_ADMIN_PASSWORD=… ./segno serve`.

## Handover scenarios (Segno for Android)

`handover.py` runs `ConnectHandoverDeviceTest` and `ConnectOfflineDeviceTest` on a test emulator (default role `secondary`) with this bot as the
second device, against the local Segno: follow, phone controls drive the bot, Play inside and after the resume window,
"Play on" → This phone, the bot takes over (the phone is silent at once), a screen-off holder keeps its lease (75 s),
lost contact (airplane mode) and recovery, station Skip album / Dislike, edits from both sides, a live play counted in
the phone's index, the end of an album queue with "Continue with Unrated" (screen off: the station starts on the phone)
and with "Stop" (the tests set Segno's end-of-queue setting through its admin page and put it back to Stop); offline (airplane mode): three songs played past half count once each on Segno after reconnect and
the music goes on as the live queue held by the phone; offline the playlists show Segno's picture and stars, Continue
Listening, stations, the queue selector, shuffle and repeat are not offered. The emulator reaches the Mac's Segno and the bot as `10.0.2.2`.

```bash
python3 tools/segno-connect-client/handover.py --login <login.properties> --build
python3 tools/segno-connect-client/handover.py --login <login.properties> --test ConnectHandoverDeviceTest#a6_theBotTakesOverAndThePhoneStopsAtOnce
```

`<login.properties>` (keep it outside the repo):

```
segno.qa.url=http://10.0.2.2:4599
segno.qa.user=<local test user>
segno.qa.password=<its password>
```

It takes about 10 minutes; the logs are `build/qa/<class>-secondary.log`. The local Segno needs
`[[artwork.album.provider]] builtin = "local"` and covers in the music (embedded or `cover.jpg`) for the playlist-picture
check (else it is skipped).
