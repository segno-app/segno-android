# ADR-017: Segno Connect on Android

Status: accepted, built.

Contract: `api-v1.md` §7.9. Design and reasons: Segno Connect spec (§ numbers below are that spec's, in the Segno repository). This ADR covers the queue behaviour of the app; there are no manual queues and no client-side queue rules.

## Decision

**One live queue, Segno decides.** Each user has one live queue on Segno. Every device shows it and every control acts
on it; playback moves only through the output menu ("Play on") or an explicit play here (the car always means here).
Play goes where the music last was (spec §1, §2.7). The phone never creates a queue, writes items or asks for a lease
(spec §2.4, §3 point 10).

**Holder and viewer.** At any time the phone is one of two things:
- **Holder:** Segno granted it the lease (in a `play_here` answer or a routed `queue.command`). Its engine plays,
  its media session, notification and lock-screen player are the normal ones. `HolderSession`
  (`core/.../connect/Holder.kt`) owns the lease and makes the only writes (`PATCH …/playback` with `Segno-Lease` and
  `If-Match`; spec §2.4, §2.9). The one exception is the release of an ended session, which goes without `If-Match`
  (optional for the holder, §7.6) so that a write that just stepped the version cannot turn it into a
  `version_conflict`. Every `track` write says why the item changed (`cause`, §7.6): `auto` when a song ended and the
  engine went on (repeat all included), `repeat` for a repeat-one restart, `next`, `previous` or `jump` for a press here
  or a routed command, and `resume` when the phone re-reports its item (after a lost write).
- **Paused here:** a pause is a `paused` state write, which ends the lease (§7.9.4, BP-LEASE-03). The queue stays in the
  engine with its notification and lock-screen player; the phone holds no lease and writes nothing. Next, Previous, seek
  and queue-row taps go out as `live/command` like a viewer's, and the engine follows the place Segno applied. Play is
  `live/command play`, sent only once the paused write is answered (a pause arriving later would end the fresh lease):
  its `play_here` lease plays on without a restart, at the position Segno has. A routed `play` with `lease` is a routed
  start like the others: it reads the queue, starts at Segno's place and is confirmed by audio. A pause the resume
  overtook is not sent (again). Only a write with `state: paused` ends a lease; seeks and track writes keep it. When the
  resume window ends (`resumeWindowEndsAt` of the live view, else 10 minutes after the pause) the queue leaves the
  engine and the phone is a viewer; it also ends when another queue becomes live or another device holds this one.
  Play without an answer from Segno plays the paused songs on as the phone's own (offline fallback below).
- **Viewer:** another device plays, or nothing plays. The engine is released (no audio, no buffering, no read-ahead);
  the session shows the live queue from `LiveStore` (`core/.../connect/LiveStore.kt`), and every control, start, edit,
  Clear, shuffle and repeat is a `live/command` or `live/edit` (`LiveCommands.kt`; spec §2.5, §2.6). Transport commands
  from outside the app (media keys, system controls, watches) are refused while viewing; only the app's own UI and the
  car host may send them (`ViewerCommands`). One exception: a headset or Bluetooth Play (also the play-pause toggle)
  plays here, `play` with `target: "here"`; their Pause stays refused.

**Live connection only while the app is in front, playing or paused here.** `ConnectHost` opens the events socket
(`ConnectLink`) when the UI is visible, the phone plays, or the playback service holds the queue paused here inside its
resume window (Segno routes Play to a paused last player only while it is present, §7.9.7). It closes the socket 5 s
after none is true, but not before 10 s have passed since a finished release (the two waits overlap, about 10 s in
all), so Segno's end-of-queue station start can still reach a background phone (spec §2.12). The paused queue lives in
the playback service: deep sleep in the background (BAT-7) ends it, and the socket with it, whether the service stops
itself or a bound UI keeps it; it closes at once then, before a tunnel the app started goes off. These closes are `1000`, so Segno keeps the phone present for its 5 s reconnect grace. A quit (the
task swiped away while the phone does not play, paused here included) closes it with `4000` "quit" after the lease's
release and the last activity's stop, unless the app is back in front or playing by then, so Segno shows the phone gone at once (§7.9.7, §7.9.16 step 9); a sign-out needs no
close of its own, Segno's logout ends the phone's presence. No background listening, no foreground
service for an idle phone, no client heartbeat: the only periodic traffic is the holder's lease renewal (a heartbeat write every `renewMs` while playing; the lease lasts 70 s
after the last write, §7.9.4). Every (re)connect and resync reads `GET /live` fresh; a `GET /live` that crosses a
`live.updated` is dropped (spec §2.3). A holder that missed its `stop` while the socket was closed lets go when the live
view shows another holder, or nobody while it is not playing.

**Holder writes are serialized.** One write at a time (a mutex), each with the `If-Match` its predecessor's answer
gave. A write without an answer makes the next one a track write; `409 version_conflict` adopts Segno's queue and
sends the write once more (a track write when Segno's song differs); `409 lease_lost` stops at once, except for a
paused write: the lease is over as the pause wanted, and the queue stays paused here. A paused write without an answer,
or whose conflict could not be settled, is sent again (2 s, 5 s, then every 10 s) until Segno answers it or the lease it went with has run
out (70 s after the last accepted write); a Play here waits for that answer, at most 16 s. A track write after a lost
one is written with the lost change's `cause`, else `resume`; a press that changed nothing (Next at the end) has none.
State writes never name the current item (only track writes do). A routed start confirms only once the engine really
produces audio, else it answers `cannot_play` and the old holder plays on (spec §2.9). The queue read and the wait for
audio count from the command's arrival and end with the command's `expiresAt` (Segno gives up 1 s later and the answer
needs that second); a read that takes longer is answered `unreachable`, so nothing starts late.

**Routed commands one at a time.** `queue.command` frames go through one channel in the order Segno sent them;
`HolderExecutor` carries them out. While paused here Segno applies `next`, `previous`, `seek` and `jump` itself; one
routed while the paused write was on its way is logged and dropped, so the engine and Segno stay on the same item.
Expired commands are skipped, `stop` included (a stop missed that way is caught by the fresh live view); a `stop`
naming a lease this phone neither holds nor starts with is ignored (§7.9.8). An older session ending never ends a
newer one.
`items` is a notice: the holder reads the newer list and keeps the current song playing; it writes only when Segno's
current song differs from the one playing (a track write), never to answer the command (§7.9.9).
A routed `jump` whose `songId` is not the song this phone's list has at `index` (an edit not read yet) reads the
queue first, as `items` does, and then jumps, so it plays the item Segno has there (§7.9.8). The read ends with the
command; a failed read is answered `unreachable` and nothing moves, and a pause meanwhile leaves the move to Segno.

**The media session ends when playback moves away.** Becoming a viewer (stop, transfer away, follow) leaves the
foreground and removes the media notification and lock-screen player; holding again brings them back (spec §3). System playback resumption and the car's Play send `live/command play`, never the saved local copy; while another device plays, no resume card is offered.

**Offline fallback.** While Segno cannot be reached, `QueueSync` restores the phone's local copy of its last queue and
plays it from the phone's music, plain: no stars, Continue Listening, DJs, queue selector, shuffle, repeat or DJ
buttons. Plays go to the outbox (only plays Segno could not see; spec §2.13). On reconnect while offline music plays,
one `load {songIds, index, positionMs, target: here}` hands it to Segno and the phone becomes the holder without a
restart. After a long outage while holding, Segno re-grants the lease to the returning holder's write.

**Tailscale hooks.** Only with "Switch Tailscale on" in Settings (requirements §3b): `ConnectLink` calls `TailscaleSwitch.ensure()` before opening the socket;
a tunnel turned on only for the live view goes off when the UI leaves and nothing played; a tunnel the app started goes
off when the default network becomes Wi-Fi. A tunnel the user started is never touched.

## Consequences

- Segno owns the queue rules (wake reads, take-back, stations, end of queue). The client has none. `QueueSync` is only
  the local copy keeper.
- A phone in the background that is not playing (and not paused here inside the resume window) learns nothing until it
  comes to the front: it shows the last live view it stored, then catches up.
- Home's "now playing" album is Segno's `nowPlayingAlbumId` (§7.9.3); the app keeps no rule of its own.
- Device tests: `ConnectHandoverDeviceTest` and `ConnectOfflineDeviceTest` with the Python test device
  (`tools/segno-connect-client`) against a local Segno; unit tests in `core/src/test/.../connect/`.
