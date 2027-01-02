package io.github.segno_app.android.connect

import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import io.github.segno_app.android.SegnoApp
import io.github.segno_app.android.playback.LiveAction
import io.github.segno_app.android.playback.LiveDisplay
import io.github.segno_app.android.playback.PlaybackDependencies
import io.github.segno_app.android.playback.QueueMediaItems
import io.github.segno_app.android.playback.SegnoPlayer
import io.github.segno_app.android.playback.sentPositionMs
import io.github.segno_app.core.connect.*
import io.github.segno_app.core.playback.PlaybackController
import io.github.segno_app.core.queues.SegnoQueue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock

/**
 * Connect v2 playback service adapter bridging [SegnoPlayer] / [PlaybackController] with the shared
 * Rust `segno-core` state machine owned by [ConnectHost].
 */
class ConnectPlayback(
    private val app: SegnoApp,
    private val scope: CoroutineScope,
    private val controller: PlaybackController,
) {
    private val host = app.connect
    private val log = host::log
    val engine = EngineHolderPlayer(controller, scope) { song -> PlaybackDependencies.resolveEntry(QueueMediaItems.from(song)) }
    private var player: SegnoPlayer? = null
    private val resolved = ViewerSongs<io.github.segno_app.core.model.Song, MediaItem>()
    private val insertUndos = InsertUndos()
    private val coldPlay = ColdPlayTracker(controller.state.value)
    @Volatile private var coldOfflineLocal = false

    private fun recordColdPlay(play: ColdPlayTracker.RecordedPlay) {
        app.plays.coordinator.onPlay(play.songId, play.playedMs, play.startedAt, play.endedAt, null, playId = play.playInstanceId)
    }

    fun attach(player: SegnoPlayer) {
        this.player = player
        host.attachPlayer(engine)
        host.queueReplaced = { insertUndos.clear() }
        host.resumePlay = { here -> resume(here) }
        host.ownStart = {
            coldOfflineLocal = true
            player.refreshLive()
        }

        // Track cold offline-started local playback (when segno-core is Idle or paused OfflineLocal) using the same 60 s
        // or natural-end rule as segno-core, preserving attempt identity when handing over on reconnect.
        scope.launch {
            controller.state.collect { st ->
                if (holding() || (offlineLocal() && !coldOfflineLocal)) {
                    coldOfflineLocal = false
                    coldPlay.reset(st)
                } else {
                    if (st.isPlaying) {
                        coldOfflineLocal = true
                    }
                    coldPlay.observe(st, controller.positionMs, SystemClock.elapsedRealtime(), System.currentTimeMillis())
                        ?.let(::recordColdPlay)
                }
            }
        }

        // Periodic 1 s position sampler while playing locally offline (both cold-offline and segno-core OfflineLocal)
        // so 60 s play qualification fires promptly without waiting for a manual command or track end.
        scope.launch {
            while (isActive) {
                delay(1_000L)
                if (!controller.isPlaying) continue
                val pos = controller.positionMs.coerceAtLeast(0L)
                if (offlineLocal()) {
                    host.machine?.reportPosition(pos)
                } else if (!holding() && coldOfflineLocal) {
                    coldPlay.sample(controller.state.value, pos, SystemClock.elapsedRealtime(), System.currentTimeMillis())
                        ?.let(::recordColdPlay)
                }
            }
        }

        scope.launch {
            host.store.state.collectLatest { s ->
                // Wait for the first authoritative live snapshot (!catchingUp) before deciding yield vs. handover;
                // run before resolve(q) so Room index lookup never delays handing over an actively playing offline track.
                if (s.connected && !s.stale && !s.catchingUp && coldOfflineLocal && !holding() && !offlineLocal()) {
                    coldOfflineLocal = false
                    if (controller.isPlaying) {
                        val ap = s.activePlayer
                        val remotePlaying = ap != null && ap.deviceId != host.deviceId
                        if (remotePlaying) {
                            log("cold offline: yielding to ${ap.deviceName.ifBlank { "another device" }}")
                            controller.clear()
                        } else {
                            val songIds = controller.queue.map { it.songId }
                            val idx = controller.currentIndex ?: 0
                            val pos = controller.positionMs.coerceAtLeast(0L)
                            val c = host.commands
                            if (songIds.isNotEmpty() && c != null) {
                                val (maybePlay, handover) = coldPlay.prepareHandover(
                                    controller.state.value,
                                    pos,
                                    SystemClock.elapsedRealtime(),
                                    System.currentTimeMillis(),
                                )
                                maybePlay?.let(::recordColdPlay)
                                handover?.let { host.machine?.seedPlayProgress(it.playInstanceId, it.heardMs, it.recorded) }
                                log("cold offline: handing over local queue (${songIds.size} songs) at $idx @ ${pos}ms")
                                host.machine?.markColdHandover(songIds, idx)
                                scope.launch {
                                    serial.withLock {
                                        bounded {
                                            c.loadSongs(
                                                songIds,
                                                idx,
                                                here = true,
                                                positionMs = pos,
                                                playInstanceId = handover?.playInstanceId,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                val q = s.queue
                // Never resolve empty entries while slim itemsOmitted is awaiting hydration.
                if (q != null && !q.itemsOmitted && resolved.stale(q.id, q.resolvedVersion)) resolve(q)
                if (viewer() != null && !controller.isPlaying && controller.releaseIdle()) {
                    log("viewer: engine released")
                }
                player.refreshLive()
            }
        }
        scope.launch {
            app.librarySync.completed.collect {
                val q = host.store.state.value.queue ?: return@collect
                if (q.itemsOmitted || !resolved.stale(q.id, q.resolvedVersion, indexChanged = true)) return@collect
                resolve(q)
                if (resolved.shows(q.id, q.resolvedVersion)) player.refreshLive()
            }
        }
        scope.launch {
            app.reachability.state.map { it.reachable }.distinctUntilChanged().collect { reachable ->
                if (!reachable) restoreOwnCopy()
            }
        }
    }

    fun detach() {
        host.attachPlayer(null)
        host.resumePlay = null
        host.ownStart = null
        host.queueReplaced = null
    }

    fun foregroundRefused() {
        log("foreground start refused by Android")
        engine.foregroundRefused()
        if (holding()) host.machine?.pauseHere()
    }

    /** Headphone disconnect (`ACTION_AUDIO_BECOMING_NOISY`). */
    fun pauseHere() {
        host.pauseHere()
    }

    /** Releases active playback cleanly on app exit / sign-out. */
    suspend fun releaseForExit() {
        if (!holding()) return
        val c = host.commands ?: return
        withTimeoutOrNull(COMMAND_TIMEOUT_MS) { host.serial.withLock { c.pause() } }
    }

    fun forgetUndos() = insertUndos.clear()

    /** Connect owns the queue while signed in and either online or actively playing a Connect queue. */
    fun active(): Boolean = host.commands != null && host.deviceId != null &&
        (holding() || offlineLocal() || app.reachability.state.value.reachable)

    fun holding(): Boolean = host.machine?.isOnlineActive() == true
    private fun offlineLocal(): Boolean = host.machine?.isOfflineLocal() == true
    private fun locallyPaused(): Boolean {
        val q = host.store.state.value.queue ?: return false
        return controller.queue.isNotEmpty() && host.machine?.isLocallyPausedOn(q.id, q.itemsVersion) == true
    }

    /** Upcoming songs in the followed live queue (for waveform preloading). */
    fun followedUpcoming(count: Int): List<String>? {
        if (viewer() == null) return null
        val q = host.store.state.value.queue ?: return null
        return q.resolvedItems.orEmpty().drop(q.resolvedIndex.coerceAtLeast(0)).take(count)
    }

    /** Non-null while this device views the live queue without actively playing it locally. */
    fun viewer(): LiveDisplay? {
        if (!active() || holding() || offlineLocal() || coldOfflineLocal || locallyPaused()) return null
        val s = host.store.state.value
        val q = s.queue ?: return LiveDisplay(emptyList(), 0, false, "off") { 0 }
        val items = if (!q.itemsOmitted && resolved.shows(q.id, q.resolvedVersion)) resolved.items else placeholders(q)
        return LiveDisplay(
            items = items,
            currentIndex = q.resolvedIndex,
            playing = q.state == LiveState.PLAYING && s.activePlayer != null && !s.stale && !s.catchingUp,
            repeat = q.repeat,
        ) { s.positionAt(SystemClock.elapsedRealtime()) }
    }

    /**
     * True when this device is only following another device and should suppress the media notification and
     * foreground service. Returns false when this device paused playback locally and still holds the queue
     * in its local controller (so DeepSleep keeps the notification for its grace window).
     */
    fun suppressNotification(): Boolean {
        if (viewer() == null) return false
        val ap = host.store.state.value.activePlayer
        if (ap != null && ap.deviceId != host.deviceId) return true
        return controller.queue.isEmpty()
    }

    private val serial get() = host.serial

    private fun localIntentHere(): Boolean = host.localIntentHere()

    fun send(action: LiveAction) {
        val c = host.commands ?: return
        val car = host.carRequest()
        val here = localIntentHere()
        val liveQueue = host.store.state.value.queue
        val call: suspend () -> Outcome = when (action) {
            LiveAction.Play -> { { c.play(here) } }
            LiveAction.Pause -> {
                if (car && !holding()) { log("viewer: car pause ignored"); return }
                { c.pause() }
            }
            LiveAction.Next -> { { c.next() } }
            LiveAction.Previous -> { { c.previous() } }
            is LiveAction.Seek -> { { c.seek(action.positionMs) } }
            is LiveAction.Jump -> {
                val i = serverIndex(action.index) ?: return
                val id = songIdAt(action.index)
                val entryId = entryIdAt(i)
                suspend { c.jump(i, id, action.positionMs, entryId = entryId, here = here) }
            }
            is LiveAction.Load -> {
                insertUndos.clear()
                action.playlistId?.let { id -> { c.loadPlaylist(id, action.index, here) } }
                    ?: { c.loadSongs(action.songIds, action.index, action.name, here, action.sentPositionMs) }
            }
            is LiveAction.Add -> add(c, action)
            is LiveAction.Remove -> {
                val entryIds = action.indices.mapNotNull { shown -> serverIndex(shown)?.let(::entryIdAt) }
                if (entryIds.isEmpty()) return
                suspend { c.removeEntries(entryIds) }
            }
            is LiveAction.Move -> {
                val from = serverIndex(action.from) ?: return
                val to = serverIndex(action.at) ?: action.at
                val entryId = entryIdAt(from) ?: return
                val baseVer = liveQueue?.itemsVersion
                suspend { c.moveEntries(listOf(entryId), to, baseVer) }
            }
            LiveAction.Clear -> if (liveQueue?.resolvedItems.isNullOrEmpty()) return else { insertUndos.clear(); { c.newQueue() } }
            is LiveAction.Repeat -> { { c.repeat(action.mode) } }
            is LiveAction.MoveBlock -> {
                val g = groupMove(action) ?: return
                val entryIds = g.indices.mapNotNull(::entryIdAt)
                if (entryIds.isEmpty()) return
                val baseVer = liveQueue?.itemsVersion
                suspend { c.moveEntries(entryIds, g.at, baseVer) }
            }
        }
        scope.launch {
            val outcome = serial.withLock { bounded(call) }
            if (playsLocallyWithoutAnswer(outcome)) when (action) {
                LiveAction.Play -> if (playOwnQueue()) { log("play: no answer, playing local queue"); return@launch }
                is LiveAction.Load -> action.offline?.let { start ->
                    log("load: no answer, playing locally")
                    coldOfflineLocal = true
                    start()
                    player?.refreshLive()
                    return@launch
                }
                else -> Unit
            }
            if (action is LiveAction.Load && outcome is Outcome.Failed && outcome.code == LiveCommands.EMPTY_QUEUE) {
                android.widget.Toast.makeText(app, "Nothing to play right now", android.widget.Toast.LENGTH_SHORT).show()
            }
            handleOutcome(outcome)
        }
    }

    private suspend fun playOwnQueue(): Boolean {
        if (controller.queue.isEmpty()) {
            val own = app.sessions.connected?.let { io.github.segno_app.android.playback.OwnQueueFiles.saved(app, it) } ?: return false
            if (!controller.queue.isEmpty() || holding()) return false
            controller.replaceQueue(own.entries, own.currentIndex, own.positionMs, true)
        } else {
            if (controller.status == "Finished") controller.play(0) else controller.play()
        }
        coldOfflineLocal = true
        player?.refreshLive()
        return true
    }

    private suspend fun restoreOwnCopy() {
        if (holding() || offlineLocal() || !controller.queue.isEmpty() || host.commands == null) return
        if (app.queueSync?.restoreLocalCopy() == true) {
            log("offline: the phone's own copy restored paused")
            player?.refreshLive()
        }
    }

    fun resume(here: Boolean) {
        scope.launch {
            val c = host.commands ?: return@launch
            val targetHere = here || localIntentHere()
            app.tailscale.ensure()
            val o = serial.withLock {
                val played = bounded { c.play(targetHere) }
                if (played is Outcome.Failed && played.code == "empty_queue") {
                    bounded { c.loadStation(io.github.segno_app.core.sync.PlayMusic.LIKED_STATION, targetHere) }
                } else played
            }
            if (playsLocallyWithoutAnswer(o)) {
                if (playOwnQueue()) { log("resume: no answer, playing local queue"); return@launch }
            }
            handleOutcome(o)
        }
    }

    private fun handleOutcome(o: Outcome) {
        (o as? Outcome.Applied)?.queue?.id?.let(insertUndos::keepOnly)
        if (o is Outcome.Failed && o.status == 401) {
            app.sessions.connected?.token?.let { scope.launch { app.sessions.segnoUnauthorized(it) } }
        }
        player?.refreshLive()
    }

    // ---- Stations, queues, modes ----

    fun liveStation(): io.github.segno_app.core.sync.StationState {
        val q = host.store.state.value.queue ?: return io.github.segno_app.core.sync.StationState()
        val id = q.station ?: return io.github.segno_app.core.sync.StationState()
        return io.github.segno_app.core.sync.StationState(id, app.stations.name(id) ?: q.name)
    }

    suspend fun station(action: String, args: android.os.Bundle): io.github.segno_app.core.sync.StationResult {
        val c = host.commands ?: return io.github.segno_app.core.sync.StationResult.Unavailable
        val here = localIntentHere()
        return when (action) {
            io.github.segno_app.android.playback.START_STATION -> {
                val id = args.getString(io.github.segno_app.android.playback.StationCommands.ARG_STATION)
                    ?: return io.github.segno_app.core.sync.StationResult.Unavailable
                val name = args.getString(io.github.segno_app.android.playback.StationCommands.ARG_NAME) ?: id
                insertUndos.clear()
                val o = serial.withLock { bounded { c.loadStation(id, here) } }
                handleOutcome(o)
                when {
                    o is Outcome.Failed && o.code == "nothing_to_play" -> io.github.segno_app.core.sync.StationResult.NothingToPlay(name)
                    o is Outcome.Failed -> io.github.segno_app.core.sync.StationResult.CouldNotStart(name)
                    else -> io.github.segno_app.core.sync.StationResult.Started(id, name)
                }
            }
            io.github.segno_app.android.playback.SKIP_ALBUM -> {
                val o = serial.withLock { bounded { c.skipAlbum() } }
                handleOutcome(o)
                if (o is Outcome.Failed) io.github.segno_app.core.sync.StationResult.CouldNotSkip
                else io.github.segno_app.core.sync.StationResult.Skipped
            }
            io.github.segno_app.android.playback.DISLIKE_ALBUM -> {
                val q = host.store.state.value.queue
                val stationId = q?.station
                val (albumId, albumName) = dislikedAlbum(following = active() && !holding(), q?.now, controller.currentEntry)
                if (stationId == null || albumId == null) {
                    io.github.segno_app.core.sync.StationResult.CouldNotDislike(albumName)
                } else {
                    val o = serial.withLock { bounded { c.dislike(albumId) } }
                    handleOutcome(o)
                    if (o is Outcome.Failed) io.github.segno_app.core.sync.StationResult.CouldNotDislike(albumName)
                    else io.github.segno_app.core.sync.StationResult.Disliked(stationId, app.stations.name(stationId) ?: stationId, albumId, albumName)
                }
            }
            else -> io.github.segno_app.core.sync.StationResult.Unavailable
        }
    }

    fun stationActive(): Boolean = host.store.state.value.queue?.station != null

    suspend fun switch(queueId: String): Boolean {
        val c = host.commands ?: return false
        val here = localIntentHere()
        insertUndos.clear()
        val o = serial.withLock { bounded { c.switch(queueId, here = here) } }
        handleOutcome(o)
        return o !is Outcome.Failed
    }

    fun toggleShuffle() {
        val on = host.store.state.value.queue?.shuffle != true
        scope.launch {
            val c = host.commands ?: return@launch
            handleOutcome(serial.withLock { bounded { c.shuffle(on) } })
        }
    }

    private fun groupMove(a: LiveAction.MoveBlock): LiveMoves.Group? {
        val items = host.store.state.value.queue?.resolvedItems ?: return null
        val shownSize = viewer()?.items?.size ?: controller.queue.size
        val (from, count, target) = LiveMoves.serverBlock(a.from, a.to, a.at, shownSize, items.size, ::serverIndex) ?: return null
        return LiveMoves.group(items, from, count, target)
    }

    private suspend fun bounded(call: suspend () -> Outcome): Outcome =
        withTimeoutOrNull(COMMAND_TIMEOUT_MS) { call() } ?: Outcome.Failed(0, null).also { log("command: no answer in time") }

    private fun add(c: LiveCommands, a: LiveAction.Add): suspend () -> Outcome {
        val shownSize = viewer()?.items?.size ?: controller.queue.size
        val current = viewer()?.currentIndex ?: controller.currentIndex ?: -1
        val beforeIds = host.store.state.value.queue?.entries?.map { it.entryId }?.toSet().orEmpty()
        val tracked = a.entryIds.toSet().takeIf { it.isNotEmpty() && a.entryIds.size == a.songIds.size }
        tracked?.let(insertUndos::sent)
        fun kept(kind: InsertUndo.Add, call: suspend () -> Outcome): suspend () -> Outcome =
            { call().also { o -> tracked?.let { insertUndos.answered(it, InsertUndo.of(kind, a.songIds, o, beforeIds)) } } }
        return when (a.at) {
            shownSize -> kept(InsertUndo.Add.Append) { c.append(a.songIds) }
            current + 1 -> kept(InsertUndo.Add.PlayNext) { c.playNext(a.songIds) }
            else -> {
                val at = serverIndex(a.at) ?: a.at
                val afterId = if (at > 0) entryIdAt(at - 1) else null
                kept(InsertUndo.Add.Insert(at)) { c.insertAfter(a.songIds, afterId) }
            }
        }
    }

    fun undoInsert(entryIds: Set<String>) {
        val c = host.commands ?: return
        scope.launch {
            val o = serial.withLock {
                if (host.commands !== c) return@withLock null
                val undo = insertUndos.take(entryIds) ?: return@withLock null
                if (!undo.sendable(host.store.state.value, host.store.state.value.queue?.id.takeIf { holding() })) {
                    return@withLock null
                }
                withTimeoutOrNull(COMMAND_TIMEOUT_MS) { undo.undo(c) }
            } ?: return@launch
            if (host.commands !== c) return@launch
            if (o is Outcome.Failed) log("undo: refused (${o.code ?: o.status}), dropped")
            handleOutcome(o)
        }
    }

    private fun serverIndex(shown: Int): Int? = if (holding() || locallyPaused()) engine.serverIndexOf(shown) else shown
    private fun songIdAt(shown: Int): String? =
        if (holding() || locallyPaused()) engine.songIdAt(shown) else host.store.state.value.queue?.resolvedItems?.getOrNull(shown)
    private fun entryIdAt(serverIndex: Int): String? = host.store.state.value.queue?.entryIdAt(serverIndex)

    // ---- Viewer items ----

    private suspend fun resolve(q: SegnoQueue) {
        val session = app.sessions.connected ?: return
        resolved.resolve(
            q.id,
            q.resolvedVersion,
            q.resolvedItems.orEmpty(),
            { host.store.state.value.queue?.let { it.id to it.resolvedVersion } },
            read = { ids ->
                val fromIndex = io.github.segno_app.core.segno.IndexReader(app.libraryStore(session.accountKey)).songs(ids)
                val cached = host.machine?.cachedQueueFor(q.id)?.songs
                if (cached.isNullOrEmpty() || fromIndex.size >= ids.size) fromIndex
                else LinkedHashMap(fromIndex).apply {
                    for (id in ids) if (id !in this) cached[id]?.let { put(id, it) }
                }
            },
            item = { QueueMediaItems.from(it) },
        ) { i, id -> placeholder(q, i, id) }
    }

    private var placeholderKey: Pair<String, Long>? = null
    private var placeholderItems: List<MediaItem> = emptyList()
    private fun placeholders(q: SegnoQueue): List<MediaItem> {
        val key = q.id to q.resolvedVersion
        if (placeholderKey != key) {
            placeholderItems = q.resolvedItems.orEmpty().mapIndexed { i, id -> placeholder(q, i, id) }
            placeholderKey = key
        }
        return placeholderItems
    }

    private fun placeholder(q: SegnoQueue, index: Int, songId: String): MediaItem {
        val now = q.now?.takeIf { index == q.resolvedIndex && it.songId == songId }
        return MediaItem.Builder().setMediaId("song/$songId").setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(now?.title ?: "Unavailable").setArtist(now?.artistName).setAlbumTitle(now?.albumName)
                .setDurationMs(now?.durationMs?.takeIf { it > 0 })
                .setExtras(android.os.Bundle().apply {
                    q.resolvedAlbumIds?.getOrNull(index)?.let { putString("albumId", it) }
                    now?.cover?.id?.let { putString("coverArtId", it) }
                    now?.albumRating?.let { putInt("albumRating", it) }
                }).build()
        ).build()
    }

    private companion object {
        const val COMMAND_TIMEOUT_MS = 8_000L
    }
}

internal fun dislikedAlbum(
    following: Boolean,
    now: io.github.segno_app.core.queues.QueueNow?,
    entry: io.github.segno_app.core.playback.QueueEntry?,
): Pair<String?, String> =
    if (following) now?.albumId to now?.albumName.orEmpty() else entry?.albumId to entry?.album.orEmpty()
