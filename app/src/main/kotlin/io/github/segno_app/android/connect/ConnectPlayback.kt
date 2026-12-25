package io.github.segno_app.android.connect

import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import io.github.segno_app.android.SegnoApp
import io.github.segno_app.android.playback.SegnoPlayer
import io.github.segno_app.android.playback.LiveAction
import io.github.segno_app.android.playback.LiveDisplay
import io.github.segno_app.android.playback.sentPositionMs
import io.github.segno_app.android.playback.PlaybackDependencies
import io.github.segno_app.android.playback.QueueMediaItems
import io.github.segno_app.core.connect.*
import io.github.segno_app.core.playback.PlaybackController
import io.github.segno_app.core.queues.SegnoQueue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.sync.withLock
import java.time.Instant

/**
 * Segno Connect in the playback service, as the session player ([SegnoPlayer]) uses it. As a viewer the session shows the
 * live queue with the engine empty; as the holder the engine plays and [session] writes. Every control becomes a
 * command (§3); a `play_here` answer starts the holder ([HolderSession.start], the one start routine). Main thread.
 */
class ConnectPlayback(
    private val app: SegnoApp,
    private val scope: CoroutineScope,
    private val controller: PlaybackController,
) {
    private val host = app.connect
    private val log = host::log
    val engine = EngineHolderPlayer(controller, scope) { song -> PlaybackDependencies.resolveEntry(QueueMediaItems.from(song)) }
    val session = HolderSession(scope, engine, holderTransport { app.sessions.connected?.segno }, log,
        onEnded = { reason -> log("holder ended: $reason"); player?.refreshLive() },
        // Armed before the finished release goes out (the live view may drop the lease before its answer).
        onFinishing = { host.finishedHere() },
        // A revoked device token ends the session, as for the commands' 401.
        onUnauthorized = { app.sessions.connected?.token?.let { scope.launch { app.sessions.segnoUnauthorized(it) } } },
        // The lease's age counts deep sleep too (the other Connect clocks' elapsedRealtime).
        nowMs = SystemClock::elapsedRealtime, resultTimeoutMs = { host.resultTimeoutMs() })
    private val executor = HolderExecutor(session, engine, log)
    private var player: SegnoPlayer? = null
    /** Own music started without Segno stays the phone's own until it is handed over. */
    private val ownMusic = OwnMusic()
    /** The first fresh view of each socket opening (its `GET /live`): Segno answers again. */
    private val freshViews = FreshViews()

    /** The live queue's songs, resolved from the index (key: queue id + version; again after a sync while any is missing). */
    private val resolved = ViewerSongs<io.github.segno_app.core.model.Song, MediaItem>()

    fun attach(player: SegnoPlayer) {
        this.player = player
        host.executor = { command, serverTime -> withContext(Dispatchers.Main.immediate) { executor.handle(command, serverTime) } }
        host.resumeOutcome = { o -> withContext(Dispatchers.Main.immediate) { outcome(o) } }
        host.queueReplaced = { insertUndos.clear() }
        host.resumePlay = { here -> resume(here) }
        host.ownStart = { if (!session.holding) { ownMusic.started(); player?.refreshLive() } }
        scope.launch {
            host.store.state.collectLatest { s ->
                val q = s.queue
                if (q != null && resolved.stale(q.id, q.version)) resolve(q)
                // As the holder the player follows Segno's repeat mode locally (§2.15).
                if (session.holding && q?.id == session.queueId) q?.let { engine.followRepeat(it.repeat) }
                // A stop missed while the socket was closed: the fresh live view says who holds.
                host.deviceId?.let { me -> if (session.holding) session.reconcile(s, me) }
                // As the holder follow a newer list (own edits, Skip album, Dislike) like the Mac does.
                q?.let(lists::follow)
                // A viewer's engine holds nothing loaded (no audio, no buffering, no read-ahead; lesson 3).
                if (active() && !session.holding && !controller.isPlaying && controller.releaseIdle()) log("viewer: engine released")
                player.refreshLive()
                // Segno answers again on the socket's fresh GET /live (Reachability may never have left ONLINE).
                val fresh = freshViews.fresh(s)
                // Outside collectLatest, so the hand-over's own live.updated cannot cancel it halfway.
                if (fresh) { session.connectionBack("socket reopened"); lists.connectionBack(); scope.launch { segnoBack() } }
                // The first contact after a (re)start hands back a lease of the old process.
                if (fresh && !staleLease.done) staleLeaseFreshView(s)
            }
        }
        // A queue resolved while the index was still filling (the first snapshot) showed "Unavailable" rows
        // until the queue changed. Each sync run that ended caught up reads its missing songs again (none missing: nothing).
        scope.launch {
            app.librarySync.completed.collect {
                val q = host.store.state.value.queue ?: return@collect
                if (!resolved.stale(q.id, q.version, indexChanged = true)) return@collect
                resolve(q)
                if (resolved.shows(q.id, q.version)) player?.refreshLive()
            }
        }
        // pre3 (two Wi-Fi APs): a validated network may carry the holder's write before the socket is back.
        scope.launch { app.networkRecovered.collect { session.connectionBack("network back"); lists.connectionBack() } }
        // Paused here, the socket stays open for the resume window, so Segno can route Play here (§7.9.7).
        scope.launch { session.pausedHere.collectLatest { paused -> host.pausedHere.value = paused; if (paused) resumeWindow() } }
        // Back online while the phone plays music it started offline: it becomes the live queue here.
        scope.launch {
            app.reachability.state.map { it.reachable }.distinctUntilChanged().collect { if (it) segnoBack() else restoreOwnCopy() }
        }
    }

    /** Segno answers again: own music still playing is handed over; paused, it gives way to the live queue. */
    private suspend fun segnoBack() {
        if (ownMusic.segnoBack(controller.isPlaying, session.holding)) handOverOfflineMusic() else player?.refreshLive()
    }

    private var handingOver = false
    /** Decided once on a current `GET /live` (or nothing to decide); until then each fresh view tries again. */
    private val staleLease = StaleLeaseGate<LiveCommands>()
    private var staleLeaseJob: Job? = null

    private fun staleLeaseFreshView(s: LiveState) {
        val c = host.commands ?: return
        val me = host.deviceId ?: return
        // A view without a playing lease of this phone decides it without the own GET (and the command lock).
        staleLease.freshView(s, me, c) ?: return
        if (staleLeaseJob?.isActive != true) staleLeaseJob = scope.launch { releaseStaleLease() }
    }

    /**
     * Segno still names this phone the holder of its old process's lease (killed or restarted
     * offline) while nothing plays here: released now, not shown as "playing here" until it runs out
     * ([HolderSession.releaseStaleLease]: this phone's own `GET /live`, `If-Match` v0). Under the command lock, so a command
     * sent before is counted and one sent after goes out after the release. A command sent or received ends it for good.
     */
    private suspend fun releaseStaleLease() {
        val first = staleLease.first ?: return
        val c = first.commands
        val me = host.deviceId ?: return
        fun acted() = c.recent.isNotEmpty() || host.commandReceived
        host.serial.withLock {
            if (staleLease.done) return
            // Another session since first contact (sign-out, a swap): the old one's lease went with its own release.
            if (host.commands !== c) { staleLease.done = true; return }
            if (acted()) { staleLease.done = true; return }
            if (host.store.state.value.stale) return
            session.releaseStaleLease(c::live, me, first.queueId, first.version, { controller.isPlaying || handingOver }, ::acted) ?: return
            staleLease.done = true
        }
    }

    /**
     * Music started offline that still plays at reconnect becomes the live queue
     * on this phone, the car's way: one `load {songIds, index, positionMs, target: here}` → `play_here` → the normal
     * holder, adopting the playing queue (no restart). Nothing playing: the live queue simply shows (the viewer).
     * Plays finished offline are in the outbox already; the current song may count twice within 30 s (Segno drops it).
     */
    private suspend fun handOverOfflineMusic() {
        val c = host.commands ?: return
        if (handingOver || !playingOwnOffline()) return
        val ids = controller.queue.map { it.songId }
        val index = controller.currentIndex ?: return
        handingOver = true
        try {
            log("reconnect: handing the offline music over (${ids.size} songs, index $index)")
            when (val o = serial.withLock { c.loadSongs(ids, index, here = true, positionMs = controller.positionMs) }) {
                is Outcome.PlayHere -> {
                    val continuing = playingOwnOffline()
                    // The music counts as handed over only once the holder started.
                    if (session.start(o.queue.id, o.lease, known = o.queue, continuing = continuing)) ownMusic.handedOver()
                }
                else -> log("reconnect: hand-over refused (${(o as? Outcome.Failed)?.code ?: o::class.simpleName})")
            }
            player?.refreshLive()
        } finally { handingOver = false }
    }

    /**
     * §2.13: the plays Segno could not see. Live plays (this phone holds the lease and its writes get through) are
     * Segno's own and are never uploaded; offline ones (no Connect, or the writes failing) go to the outbox.
     */
    private val plays = io.github.segno_app.core.plays.PlayTracker { play ->
        if (session.holding && !session.writesFailing) return@PlayTracker
        log("offline play recorded (${if (session.holding) "writes failing" else "offline"})")
        app.plays.coordinator.onPlay(play.songId, play.playedMs, play.startedAtMs, play.endedAtMs, session.queueId)
    }

    private fun samplePlays() {
        val s = controller.state.value
        plays.sample(s.currentOccurrence?.item?.occurrence, s.currentEntry?.songId, s.displayDurationMs,
            controller.positionMs, s.isActuallyPlaying, s.seeks, SystemClock.elapsedRealtime(), System.currentTimeMillis())
    }

    fun startPlayCounting() {
        scope.launch { controller.state.collect { samplePlays() } }
        // The coarse play tick (PlayTracker.tick): only while actually playing, restarted at each song change.
        scope.launch { plays.tick(controller.state.map { it.isActuallyPlaying to it.currentOccurrence?.item?.occurrence }) { samplePlays() } }
    }

    /**
     * The paused queue held here waits for its resume window (§7.9.7): until the live view's `resumeWindowEndsAt`, else
     * [RESUME_WINDOW_MS] after the pause. Then it ends ([HolderSession.windowOver]): the player empties, the live view
     * shows and the socket may close. Wall clock: the window is Segno's time; cancelled when the session plays or ends.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun resumeWindow() {
        val pausedAt = System.currentTimeMillis()
        host.store.state.map { windowEnd(it.snapshot?.resumeWindowEndsAt, pausedAt, RESUME_WINDOW_MS) }.distinctUntilChanged()
            .mapLatest { endsAt -> delay(endsAt - System.currentTimeMillis()) }.first()
        log("holder: resume window over")
        session.windowOver()
    }

    private companion object { const val HOLDER_WRITES_WAIT_MS = 3_000L
        /** One stuck command call holds the other controls back at most this long (then: no answer). */
        const val COMMAND_TIMEOUT_MS = 8_000L
        /** §7.9.7: Segno's default resume window, used while the live view names no end. */
        const val RESUME_WINDOW_MS = 10 * 60_000L }

    fun detach() { host.executor = null; host.resumeOutcome = null; host.resumePlay = null; host.ownStart = null; host.queueReplaced = null
        host.pausedHere.value = false }

    /** Media3 could not put the playback service in the foreground (a start from the background Android refused). */
    fun foregroundRefused() { log("foreground start refused by Android"); engine.foregroundRefused() }

    // ---- The session player's controls ----

    /** Connect owns the queue while signed in with a device and Segno answers (offline: the phone's own queue plays). */
    fun active(): Boolean = host.commands != null && host.deviceId != null &&
        (session.holding || (app.reachability.state.value.reachable && !ownMusic.own(controller.isPlaying, session.holding)))

    /** The engine plays the phone's own queue without a lease (started offline): it stays local until it stops. */
    private fun playingOwnOffline() = controller.isPlaying && !session.holding

    fun holding(): Boolean = session.holding

    /** The phone holds a lease and plays it: its controls act here. Paused (no lease, §7.9.4) they are commands. */
    fun leased(): Boolean = session.leased

    /**
     * The user's own Next, Previous or queue-row jump here under the lease: its track write says so (§7.6 `cause`).
     * [move] returns whether the item changed.
     */
    fun byHand(cause: String, move: () -> Boolean) = session.byHand(cause, move)

    /** While this phone follows another device: the live queue's current and next [count] songs (waveforms for them). */
    fun followedUpcoming(count: Int): List<String>? {
        if (viewer() == null) return null
        val q = host.store.state.value.queue ?: return null
        return q.items.orEmpty().drop(q.currentIndex.coerceAtLeast(0)).take(count)
    }

    /** Non-null while this phone shows the live queue without holding it (the engine is empty then). */
    fun viewer(): LiveDisplay? {
        if (!active() || session.holding) return null
        val s = host.store.state.value
        val q = s.queue ?: return LiveDisplay(emptyList(), 0, false, "off") { 0 }
        val items = if (resolved.shows(q.id, q.version)) resolved.items else placeholders(q)
        // (Both lists are built once per queue version: getState runs on Main for every change, lesson AA-2.)
        return LiveDisplay(items, q.currentIndex, playing = q.state == LiveState.PLAYING && q.lease != null && !s.stale && !s.catchingUp,
            repeat = q.repeat) { s.positionAt(SystemClock.elapsedRealtime()) }
    }

    /**
     * Connect commands go out one at a time, in the order they were given, so answers
     * come back in order. The answer's handling starts at once after its command (a newer start then supersedes it,
     * [HolderSession.start]). A holder's queue-row tap is a local jump; its Play first waits for that track write.
     */
    private val serial get() = host.serial

    fun send(action: LiveAction) {
        val c = host.commands ?: return
        val here = host.carRequest()
        // Indexes, songs and the add mode are read now, against the list the user acted on; one read after an
        // earlier edit landed would name the shifted song and pass Segno's index_mismatch guard.
        val call: suspend () -> Outcome = when (action) {
            LiveAction.Play -> { { c.play(here) } }
            LiveAction.Pause -> {
                // A car's pause while this phone only views (Android Auto disconnecting or losing focus after
                // the music moved on) has nothing here to pause: it must not pause the Mac. A start here gives way.
                if (here && !session.holding) { log("viewer: car pause ignored"); session.pauseWhenStarted(); return }
                suspend { session.pauseWhenStarted(); c.pause() }
            }
            LiveAction.Next -> { { c.next() } }
            LiveAction.Previous -> { { c.previous() } }
            is LiveAction.Seek -> { { c.seek(action.positionMs) } }
            is LiveAction.Jump -> { val i = serverIndex(action.index) ?: return; val id = songIdAt(action.index); { c.jump(i, id, action.positionMs) } }
            // §7.9 `load` `positionMs?`: sent only for a start inside the song (Continue), so every other load is unchanged.
            is LiveAction.Load -> { insertUndos.clear(); action.playlistId?.let { id -> { c.loadPlaylist(id, action.index, here) } }
                ?: { c.loadSongs(action.songIds, action.index, action.name, here, action.sentPositionMs) } }
            is LiveAction.Add -> add(c, action)
            is LiveAction.Remove -> {
                val indices = action.indices.map { serverIndex(it) ?: return }
                val ids = action.indices.map { songIdAt(it) ?: return }
                suspend { c.remove(indices, ids) }
            }
            is LiveAction.Move -> {
                val from = serverIndex(action.from) ?: return; val at = serverIndex(action.at) ?: action.at
                val id = songIdAt(action.from) ?: return
                suspend { c.move(from, at, id) }
            }
            // Nothing to start from an empty live queue, so nothing is sent.
            LiveAction.Clear -> if (host.store.state.value.queue?.items.isNullOrEmpty()) return else { insertUndos.clear(); { c.newQueue() } }
            is LiveAction.Repeat -> { { c.repeat(action.mode) } }
            is LiveAction.MoveBlock -> { val g = groupMove(action) ?: return; suspend { c.moveGroup(g.indices, g.at, g.songIds) } }
        }
        scope.launch {
            // Segno has the holder's own jump before Play asks it where to resume, and the paused write's answer
            // before Play brings a fresh lease (§7.9.4).
            if (action == LiveAction.Play && session.holding) { session.awaitPauseAnswered(); session.awaitWrites(HOLDER_WRITES_WAIT_MS) }
            // One stuck call holds the other controls back at most this long (then: no answer).
            val outcome = serial.withLock { bounded(call) }
            // Offline Play: no answer from Segno: Play resumes here (the holder's queue,
            // else the phone's own copy), a new start plays here: the offline fallback (ADR-017), holder or not.
            if (playsLocallyWithoutAnswer(outcome)) when (action) {
                LiveAction.Play -> if (resumeLocally()) { log("play: no answer, resuming locally"); return@launch }
                    else if (playOwnQueue()) { log("play: no answer, playing the phone's own queue"); return@launch }
                is LiveAction.Load -> action.offline?.let { start ->
                    log("load: no answer, playing locally"); ownMusic.started()
                    if (session.holding) session.stopped("offline start"); start(); return@launch }
                else -> Unit
            }
            // A load with no songs (an empty playlist) is `400 empty_queue`: a quiet word, nothing changes.
            if (action is LiveAction.Load && outcome is Outcome.Failed && outcome.code == LiveCommands.EMPTY_QUEUE && outcome.commandId != null)
                android.widget.Toast.makeText(app, "Nothing to play right now", android.widget.Toast.LENGTH_SHORT).show()
            outcome(outcome)
        }
    }

    /**
     * Play without an answer while this phone holds the queue: the queue paused here (§7.9.4) plays on as the phone's own
     * music, handed over at reconnect (ADR-017), also when its paused write has no answer yet: that write may still end
     * the lease. Not paused, it plays on under its lease. False: nothing held.
     */
    private fun resumeLocally(): Boolean {
        if (!session.holding) return false
        if (session.letGo()) ownMusic.started()
        engine.play()
        player?.refreshLive()
        return true
    }

    /**
     * A viewer's Play without an answer: the engine's own queue (kept paused) or the phone's local copy, as offline.
     * False: nothing of its own to play.
     */
    private suspend fun playOwnQueue(): Boolean {
        if (controller.queue.isEmpty()) {
            val own = app.sessions.connected?.let { io.github.segno_app.android.playback.OwnQueueFiles.saved(app, it) } ?: return false
            if (!controller.queue.isEmpty() || session.holding) return false
            ownMusic.started()
            controller.replaceQueue(own.entries, own.currentIndex, own.positionMs, true)
        } else { ownMusic.started(); if (controller.status == "Finished") controller.play(0) else controller.play() }
        player?.refreshLive()
        return true
    }

    /**
     * Segno went out of reach while this phone only viewed (the engine empty): the saved copy comes back
     * paused through the keeper, as at an offline start, so the mini player and Play have the phone's own queue.
     */
    private suspend fun restoreOwnCopy() {
        if (session.holding || !controller.queue.isEmpty() || host.commands == null) return
        if (app.queueSync?.restoreLocalCopy() == true) { log("offline: the phone's own copy restored paused"); player?.refreshLive() }
    }

    /**
     * A Play to a cold service (Bluetooth, headset, the car on connect) while Segno answered last, and a
     * viewer's headset/Bluetooth Play: `play`, with `target: "here"` when [here] (the car, a media key;
     * [io.github.segno_app.android.playback.ViewerCommands]). An empty live queue starts the Liked station, as "Play music" does
     * ([io.github.segno_app.core.sync.PlayMusic]); no answer from Segno plays the phone's own queue here (offline is a fallback,
     * handed over at reconnect).
     */
    fun resume(here: Boolean) {
        scope.launch {
            val c = host.commands ?: return@launch
            val here = here || host.carRequest()
            // A cold Play away from home with the tunnel off: Tailscale first (a probe when it answers).
            app.tailscale.ensure()
            // §7.9.4: not before the paused write's answer (a late pause would end the fresh lease).
            session.awaitPauseAnswered()
            val o = serial.withLock {
                val played = bounded { c.play(here) }
                if (played is Outcome.Failed && played.code == "empty_queue") bounded { c.loadStation(io.github.segno_app.core.sync.PlayMusic.LIKED_STATION, here) } else played
            }
            if (playsLocallyWithoutAnswer(o)) {
                if (resumeLocally()) { log("resume: no answer, resuming locally"); return@launch }
                if (playOwnQueue()) { log("resume: no answer, playing the phone's own queue"); return@launch }
            }
            outcome(o)
        }
    }

    /** The held queue in a newer version with other items: read it and keep the current song playing. */
    private val lists = io.github.segno_app.core.connect.ListFollower(scope, session) { host.store.state.value.queue }

    /** One answer: `play_here` starts (or resumes) the holder here; `sent`/`applied` follow the answer's queue. */
    suspend fun outcome(o: Outcome) {
        // An answer showing another queue live ends the Undo of adds to the old one.
        when (o) { is Outcome.PlayHere -> o.queue.id; is Outcome.Applied -> o.queue?.id; is Outcome.Sent -> o.queue?.id; else -> null }?.let(insertUndos::keepOnly)
        when (o) {
            is Outcome.PlayHere -> {
                val sameSong = engine.state.value.songId != null && o.queue.items?.getOrNull(o.queue.currentIndex) == engine.state.value.songId &&
                    engine.state.value.index == o.queue.currentIndex && o.queue.items == session.items
                if (session.holding && session.queueId == o.queue.id && sameSong) {
                    // The paused queue's own resume: the engine already has the queue (§7.9.4).
                    session.resumeHeld(o.queue, o.lease)
                } else {
                    // Segno's queue in the answer is the truth (moved elsewhere meanwhile): start from it.
                    if (session.holding) session.stopped("play_here elsewhere in the queue")
                    session.start(o.queue.id, o.lease, known = o.queue)
                }
                player?.refreshLive()
            }
            is Outcome.Applied -> o.queue?.let(lists::follow)
            is Outcome.Failed -> if (o.status == 401) app.sessions.connected?.token?.let { app.sessions.segnoUnauthorized(it) }
            else -> Unit
        }
    }

    // ---- stations, queues, modes (§2.5, §2.15) ----

    /** The DJ state the session extras show: DJ mode is the live queue's station only (§2.12). */
    fun liveStation(): io.github.segno_app.core.sync.StationState {
        val q = host.store.state.value.queue ?: return io.github.segno_app.core.sync.StationState()
        val id = q.station ?: return io.github.segno_app.core.sync.StationState()
        return io.github.segno_app.core.sync.StationState(id, app.stations.name(id) ?: q.name)
    }

    /** Start a station, Skip album, Dislike: Segno does the station work and plays it where Play goes. */
    suspend fun station(action: String, args: android.os.Bundle): io.github.segno_app.core.sync.StationResult {
        val c = host.commands ?: return io.github.segno_app.core.sync.StationResult.Unavailable
        val here = host.carRequest()
        return when (action) {
            io.github.segno_app.android.playback.START_STATION -> {
                val id = args.getString(io.github.segno_app.android.playback.StationCommands.ARG_STATION) ?: return io.github.segno_app.core.sync.StationResult.Unavailable
                val name = args.getString(io.github.segno_app.android.playback.StationCommands.ARG_NAME) ?: id
                insertUndos.clear()
                val o = serial.withLock { bounded { c.loadStation(id, here) } }; outcome(o)
                when {
                    o is Outcome.Failed && o.code == "nothing_to_play" -> io.github.segno_app.core.sync.StationResult.NothingToPlay(name)
                    o is Outcome.Failed -> io.github.segno_app.core.sync.StationResult.CouldNotStart(name)
                    else -> io.github.segno_app.core.sync.StationResult.Started(id, name)
                }
            }
            io.github.segno_app.android.playback.SKIP_ALBUM -> {
                if (serial.withLock { bounded { c.skipAlbum() } }.also { outcome(it) } is Outcome.Failed) io.github.segno_app.core.sync.StationResult.CouldNotSkip
                else io.github.segno_app.core.sync.StationResult.Skipped
            }
            io.github.segno_app.android.playback.DISLIKE_ALBUM -> {
                val q = host.store.state.value.queue
                val stationId = q?.station
                // Read before the dislike: its own skip has the next album playing by the time the answer is in.
                val (albumId, albumName) = dislikedAlbum(following = active() && !session.holding, q?.now, controller.currentEntry)
                // As the Mac: no album id, no command (Segno would dislike its own, lagging album).
                if (stationId == null || albumId == null ||
                    serial.withLock { bounded { c.dislike(albumId) } }.also { outcome(it) } is Outcome.Failed)
                    io.github.segno_app.core.sync.StationResult.CouldNotDislike(albumName)
                else io.github.segno_app.core.sync.StationResult.Disliked(stationId, app.stations.name(stationId) ?: stationId, albumId, albumName)
            }
            else -> io.github.segno_app.core.sync.StationResult.Unavailable
        }
    }

    /** The live queue is a DJ's (§10.1). */
    fun stationActive(): Boolean = host.store.state.value.queue?.station != null

    /** The Queues list's pick: that queue becomes live and plays where Play goes. */
    suspend fun switch(queueId: String): Boolean {
        val c = host.commands ?: return false
        val here = host.carRequest()
        insertUndos.clear()
        val o = serial.withLock { bounded { c.switch(queueId, here = here) } }
        outcome(o); return o !is Outcome.Failed
    }

    /** The shuffle button: the live queue's shuffle mode (§2.15). */
    fun toggleShuffle() {
        val on = host.store.state.value.queue?.shuffle != true
        scope.launch { val c = host.commands ?: return@launch; outcome(serial.withLock { bounded { c.shuffle(on) } }) }
    }

    /**
     * An album drag (BP-CONN-24): one `/live/edit move` with `indices`, read against the list the user
     * dragged; Segno applies it whole or refuses it whole ([LiveMoves]).
     */
    private fun groupMove(a: LiveAction.MoveBlock): LiveMoves.Group? {
        val items = (if (session.holding) session.items else null) ?: host.store.state.value.queue?.items ?: return null
        val shownSize = viewer()?.items?.size ?: controller.queue.size
        val (from, count, target) = LiveMoves.serverBlock(a.from, a.to, a.at, shownSize, items.size, ::serverIndex) ?: return null
        return LiveMoves.group(items, from, count, target)
    }

    /** A command call bounded to [COMMAND_TIMEOUT_MS]; past it, no answer (status 0). */
    private suspend fun bounded(call: suspend () -> Outcome): Outcome =
        withTimeoutOrNull(COMMAND_TIMEOUT_MS) { call() } ?: Outcome.Failed(null, 0, null).also { log("command: no answer in time") }

    /**
     * Add to queue (at the end), Play next (right after the current item), or an insert elsewhere (§2.6). A tracked add
     * ([LiveAction.Add.entryIds]) keeps what Segno's answer says it added, for its Undo ([undoInsert]).
     */
    private fun add(c: LiveCommands, a: LiveAction.Add): suspend () -> Outcome {
        val shownSize = viewer()?.items?.size ?: controller.queue.size
        val current = viewer()?.currentIndex ?: controller.currentIndex ?: -1
        val tracked = a.entryIds.toSet().takeIf { it.isNotEmpty() && a.entryIds.size == a.songIds.size }
        tracked?.let(insertUndos::sent)
        fun kept(kind: InsertUndo.Add, call: suspend () -> Outcome): suspend () -> Outcome =
            { call().also { o -> tracked?.let { insertUndos.answered(it, InsertUndo.of(kind, a.songIds, o)) } } }
        return when (a.at) {
            shownSize -> kept(InsertUndo.Add.Append) { c.append(a.songIds) }
            current + 1 -> kept(InsertUndo.Add.PlayNext) { c.playNext(a.songIds) }
            else -> { val at = serverIndex(a.at) ?: a.at; kept(InsertUndo.Add.Insert(at)) { c.insert(a.songIds, at) } }
        }
    }

    /** The adds that may still be undone (Segno's items carry no entry ids). */
    private val insertUndos = InsertUndos()

    /** The session ended (sign-out, a swap): no add of it is undone. */
    fun forgetUndos() = insertUndos.clear()

    /**
     * AL-3 Undo of a tracked add: `/live/edit remove` of the rows its answer named, on the queue it went to. Taken inside
     * the command lock, so a fast Undo waits for its own add's answer. Quietly nothing when that add was
     * refused or got no answer, the live view is not current or shows another queue, this phone holds another queue, the
     * session changed meanwhile, or Segno refuses (`index_mismatch`: the queue shifted).
     */
    fun undoInsert(entryIds: Set<String>) {
        val c = host.commands ?: return
        scope.launch {
            val o = serial.withLock {
                // The session that made the add, still (a swap's client would 401 the next session).
                if (host.commands !== c) return@withLock null
                val undo = insertUndos.take(entryIds) ?: run { log("undo: no answered add for it, nothing to undo"); return@withLock null }
                if (!undo.sendable(host.store.state.value, session.queueId.takeIf { session.holding })) {
                    log("undo: the live queue is not the add's (or not current), dropped"); return@withLock null }
                withTimeoutOrNull(COMMAND_TIMEOUT_MS) { undo.undo(c) } ?: run { log("undo: no answer"); null }
            } ?: return@launch
            if (host.commands !== c) { log("undo: the session changed meanwhile, answer dropped"); return@launch }
            if (o is Outcome.Failed) log("undo: refused (${o.code ?: o.status}), dropped")
            outcome(o)
        }
    }

    /** The shown list's index as Segno's: the same as a viewer (one row per item), mapped as the holder. */
    private fun serverIndex(shown: Int): Int? = if (session.holding) engine.serverIndexOf(shown) else shown
    private fun songIdAt(shown: Int): String? =
        if (session.holding) engine.songIdAt(shown) else host.store.state.value.queue?.items?.getOrNull(shown)

    // ---- the viewer's items ----

    private suspend fun resolve(q: SegnoQueue) {
        val session = app.sessions.connected ?: return
        resolved.resolve(q.id, q.version, q.items.orEmpty(), { host.store.state.value.queue?.let { it.id to it.version } },
            // LibraryStore.use catches a failing read itself (logs `library.db: <Class>`, answers an empty map).
            read = { ids -> io.github.segno_app.core.segno.IndexReader(app.libraryStore(session.accountKey)).songs(ids) },
            item = { QueueMediaItems.from(it) }) { i, id -> placeholder(q, i, id) }
    }

    private var placeholderKey: Pair<String, Long>? = null
    private var placeholderItems: List<MediaItem> = emptyList()
    private fun placeholders(q: SegnoQueue): List<MediaItem> {
        val key = q.id to q.version
        if (placeholderKey != key) { placeholderItems = q.items.orEmpty().mapIndexed { i, id -> placeholder(q, i, id) }; placeholderKey = key }
        return placeholderItems
    }

    /** A song the index does not know (yet): the `now` block for the current item, else a plain row. */
    private fun placeholder(q: SegnoQueue, index: Int, songId: String): MediaItem {
        val now = q.now?.takeIf { index == q.currentIndex && it.songId == songId }
        return MediaItem.Builder().setMediaId("song/$songId").setMediaMetadata(MediaMetadata.Builder()
            .setTitle(now?.title ?: "Unavailable").setArtist(now?.artistName).setAlbumTitle(now?.albumName)
            .setDurationMs(now?.durationMs?.takeIf { it > 0 })
            .setExtras(android.os.Bundle().apply {
                q.albumIds?.getOrNull(index)?.let { putString("albumId", it) }
                now?.cover?.id?.let { putString("coverArtId", it) }
                now?.albumRating?.let { putInt("albumRating", it) }
            }).build()).build()
    }
}

/**
 * N5: the album a dislike names (id, name), read at the tap. Playing here (the holder) it is the
 * engine's current entry, the one Now Playing shows: Segno's `now` lags the engine by ~100 ms at an album boundary. Only
 * while [following] another device is `now` the newer one (the Mac's `QueueListCoordinator.dislikeCurrentAlbum`).
 */
internal fun dislikedAlbum(following: Boolean, now: io.github.segno_app.core.queues.QueueNow?, entry: io.github.segno_app.core.playback.QueueEntry?): Pair<String?, String> =
    // Both fields from one source. Following, never the engine's entry: a viewer's engine
    // may still hold a paused offline queue, an unrelated album. No album in `now`: nothing to dislike. Differs from
    // the Mac on purpose (it falls back to its player's entry while following).
    if (following) now?.albumId to now?.albumName.orEmpty() else entry?.albumId to entry?.album.orEmpty()

/**
 * §7.9.7: when the resume window of a pause at [pausedAtMs] (wall clock) ends: the live view's `resumeWindowEndsAt` when
 * it names a time after the pause (a window of this pause, not of an older one), else the default window after it.
 */
internal fun windowEnd(resumeWindowEndsAt: String?, pausedAtMs: Long, defaultMs: Long): Long =
    resumeWindowEndsAt?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }?.takeIf { it > pausedAtMs }
        ?: (pausedAtMs + defaultMs)
