package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.QueueWithSongs
import io.github.segno_app.core.queues.SegnoQueue
import io.github.segno_app.core.queues.SegnoQueueEntry
import io.github.segno_app.core.segno.SegnoClient
import io.github.segno_app.core.segno.str
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import uniffi.segno_core_ffi.*
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** Durable per-account storage for `segno-core`'s song-end play outbox JSON. */
interface OutboxStorage {
    fun load(): String?
    fun save(playsJson: String)
}

/** Atomic file-backed [OutboxStorage] using `:core`'s `atomicWrite`. */
class FileOutboxStorage(private val file: java.io.File) : OutboxStorage {
    override fun load(): String? = if (file.isFile) runCatching { file.readText() }.getOrNull() else null
    override fun save(playsJson: String) {
        file.parentFile?.mkdirs()
        io.github.segno_app.core.io.atomicWrite(file, playsJson.toByteArray())
    }
}

/**
 * Connect v2 runtime driver wrapping Rust `segno-core` ([MachineHandle] with [FfiPolicy.Mobile]).
 *
 * Strictly serializes all `MachineHandle` transitions and HTTP playback mutations (`POST /live/command`
 * and `PATCH /live/playback`) so ownership-changing commands never overtake coalesced Seek PATCHes,
 * samples live playback position before heartbeats/commands/reconnects, manages the single wake timer,
 * version-hydrates slim `itemsOmitted` live snapshots, reconciles missing songs, and drives
 * [HolderPlayer] + ordered off-Main play outbox persistence.
 */
class ConnectMachine(
    private val deviceId: String,
    private val scope: CoroutineScope,
    private val transport: ConnectTransport,
    private val store: LiveStore,
    private val outboxStorage: OutboxStorage? = null,
    private val policy: FfiPolicy = FfiPolicy.Mobile,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallMs: () -> Long = { System.currentTimeMillis() },
    private val onOpenWs: () -> Unit = {},
    private val onCloseWs: (Int) -> Unit = {},
    private val onUnauthorized: () -> Unit = {},
    private val onPlaysAccepted: () -> Unit = {},
    private val onLiveChanged: (LiveSnapshot) -> Unit = {},
    private val log: (String) -> Unit = {},
) {
    private val handle: MachineHandle
    private val mutex = Mutex()

    @Volatile private var player: HolderPlayer? = null
    private var playerObserverJob: Job? = null
    private var wakeJob: Job? = null
    private var queueFetchRetryJob: Job? = null
    private var queueFetchRetryAttempt = 0
    private var outboxWriterJob: Job? = null
    private val outboxChannel = Channel<String>(Channel.CONFLATED)
    private var closed = false
    private var generation = 0L

    // Version-keyed queue entries (for exact-version slim `itemsOmitted` hydration) and full QueueWithSongs.
    private val queueEntries = ConcurrentHashMap<String, Pair<Long, List<SegnoQueueEntry>>>()
    private val cachedQueues = ConcurrentHashMap<String, QueueWithSongs>()
    private val fetchingQueues = HashSet<String>()

    @Volatile var latestLive: LiveSnapshot? = null
        private set

    // Signaled whenever a queue finishes installing into [player] so callers (e.g. Android Auto) can await it.
    private val installedQueueFlow = MutableStateFlow<Pair<String, Long>?>(null)
    private var installSeq = 0L
    // Tracks the currently installed queue (queueId, itemsVersion) so switching cached queues never seeks in place.
    @Volatile private var installedQueueKey: Pair<String, Long>? = null
    // Pending seamless adopt for cold-offline local playback handed over to the server.
    @Volatile private var pendingColdAdopt: Pair<List<String>, Int>? = null

    // Deferred PlayNow while waiting for player attachment or queue songs fetch.
    private data class PendingPlay(
        val queueId: String,
        val songId: String,
        val entryId: String?,
        val targetIndex: Int,
        var positionMs: Long,
        val play: Boolean = true,
    )
    private var pendingPlay: PendingPlay? = null

    // Tracks confirmed gapless auto-advance or missing-song jump reconciliation so only those suppress redundant reloads.
    private var gaplessAutoAdvancedTo: Pair<Int?, String>? = null
    private var reconciledInstall: Pair<Int?, String>? = null

    // Serialized HTTP mutation queues (POST /live/command + latest-wins PATCH /live/playback).
    private data class QueuedCommand(
        val bodyJson: String,
        val drainsPatchFirst: Boolean,
        val once: Boolean,
        val deferred: CompletableDeferred<Outcome>?,
    )
    private val stagedCallers = ArrayDeque<Pair<Boolean, CompletableDeferred<Outcome>>>()
    private val cmdQueue = ArrayDeque<QueuedCommand>()
    private var cmdInFlight = false
    private var pendingPatch: String? = null
    private var patchInFlight = false

    // Tracks last observed player advance/finish counts so we emit `EngineTrackEnded` exactly once.
    private var lastAdvances = 0L
    private var lastFinished = false

    init {
        val entropy = ByteArray(16).also { SecureRandom().nextBytes(it) }
        handle = MachineHandle(deviceId, policy, entropy)
    }

    /** Attaches or detaches the playback service's [HolderPlayer]. */
    fun attachPlayer(p: HolderPlayer?) {
        playerObserverJob?.cancel()
        playerObserverJob = null
        player = p
        if (p == null) {
            installedQueueKey = null
        } else {
            val initial = p.state.value
            lastAdvances = initial.advances
            lastFinished = initial.finished
            playerObserverJob = scope.launch {
                p.state.collect { st -> onPlayerState(st) }
            }
            // Fulfill any PlayNow that arrived before the service attached its player.
            scope.launch {
                mutex.withLock {
                    if (closed) return@withLock
                    val pending = pendingPlay ?: return@withLock
                    if (!handle.isOnlineActive() && !handle.isOfflineLocal()) {
                        pendingPlay = null
                        return@withLock
                    }
                    tryFulfillPendingPlay(generation, p, pending)
                }
            }
        }
    }

    /** Starts the state machine: restores outbox off Main, starts ordered writer, then emits initial WS/fetch effects. */
    fun start() {
        val storage = outboxStorage
        if (storage != null && outboxWriterJob == null) {
            outboxWriterJob = scope.launch(ioDispatcher) {
                for (playsJson in outboxChannel) {
                    runCatching { storage.save(playsJson) }
                        .onFailure { log("persist outbox failed: ${it.javaClass.simpleName}") }
                }
            }
        }
        scope.launch {
            mutex.withLock {
                if (closed) return@withLock
                if (storage != null) {
                    val saved = withContext(ioDispatcher) {
                        runCatching { storage.load() }.getOrNull()
                    }
                    saved?.takeIf { it.isNotBlank() }?.let { jsonText ->
                        runCatching { handle.restoreOutbox(jsonText) }
                            .onFailure { log("restoreOutbox ignored: ${it.javaClass.simpleName}") }
                    }
                }
                val effects = handle.start(nowMono(), nowWall())
                runEffects(effects)
            }
        }
    }

    /** Releases native resources and cancels pending work. */
    fun close() {
        scope.launch {
            mutex.withLock {
                if (closed) return@withLock
                closed = true
                generation++
                wakeJob?.cancel()
                queueFetchRetryJob?.cancel()
                playerObserverJob?.cancel()
                outboxChannel.close()
                outboxWriterJob?.cancel()
                pendingPlay = null
                cancelQueuedCommands()
                handle.close()
            }
        }
    }

    fun isOnlineActive(): Boolean = !closed && runCatching { handle.isOnlineActive() }.getOrDefault(false)
    fun isOfflineLocal(): Boolean = !closed && runCatching { handle.isOfflineLocal() }.getOrDefault(false)
    fun outputInhibited(): Boolean = !closed && runCatching { handle.outputInhibited() }.getOrDefault(false)

    /** True while this device paused playback locally and still holds the exact live queue version in its engine. */
    fun isLocallyPausedOn(queueId: String?, itemsVersion: Long?): Boolean {
        if (closed || queueId == null || itemsVersion == null) return false
        if (isOnlineActive() || isOfflineLocal()) return false
        val live = latestLive ?: return false
        val remoteActive = live.activePlayer != null && live.activePlayer.deviceId != deviceId
        return !remoteActive && installedQueueKey == (queueId to itemsVersion)
    }

    fun currentInstallSeq(): Long = installedQueueFlow.value?.second ?: 0L

    /** Marks an outgoing cold-offline handover so its server activation adopts the running audio without restarting. */
    fun markColdHandover(songIds: List<String>, index: Int) {
        pendingColdAdopt = songIds to index
    }

    /** Seeds `segno-core` with listening progress from a cold-offline attempt handed over with the same `playInstanceId`. */
    fun seedPlayProgress(playInstanceId: String, heardMs: Long, recorded: Boolean) {
        if (closed || playInstanceId.isBlank()) return
        runCatching { handle.seedPlayProgress(playInstanceId, heardMs.coerceAtLeast(0L).toULong(), recorded) }
    }

    /** Awaits installation of [queueId] into the attached player after [afterSeq] within [timeoutMs]. */
    suspend fun awaitInstalled(queueId: String, afterSeq: Long, timeoutMs: Long = 5_000L): Boolean {
        val current = installedQueueFlow.value
        if (current != null && current.first == queueId && current.second > afterSeq) return true
        return withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            installedQueueFlow.first { it != null && it.first == queueId && it.second > afterSeq }
        } != null
    }

    fun cachedEntriesFor(queueId: String): List<SegnoQueueEntry>? = queueEntries[queueId]?.second
    fun cachedQueueFor(queueId: String): QueueWithSongs? = cachedQueues[queueId]

    /** Delivers a host [FfiEvent] to `segno-core`, syncing live position first when appropriate. */
    fun dispatch(event: FfiEvent, syncPositionFirst: Boolean = false) {
        scope.launch {
            mutex.withLock {
                if (closed) return@withLock
                if (syncPositionFirst) syncPositionLocked()
                val effects = handle.handle(nowMono(), nowWall(), event)
                runEffects(effects)
            }
        }
    }

    fun foreground(visible: Boolean) = dispatch(FfiEvent.Foreground(visible))
    fun wsConnected() = dispatch(FfiEvent.WsConnected, syncPositionFirst = true)
    fun wsDisconnected(explicitQuit: Boolean = false) = dispatch(FfiEvent.WsDisconnected(explicitQuit), syncPositionFirst = true)
    fun wsFrame(envelopeJson: String) = dispatch(FfiEvent.WsFrame(envelopeJson), syncPositionFirst = true)
    fun networkUp() = dispatch(FfiEvent.NetworkUp, syncPositionFirst = true)
    fun slept() = dispatch(FfiEvent.Slept)
    fun pauseHere() = dispatch(FfiEvent.PauseHere, syncPositionFirst = true)
    fun signOut() = dispatch(FfiEvent.SignOut)

    /**
     * Submits a Connect v2 `LiveCommand` JSON through `segno-core` and awaits its HTTP [Outcome].
     * Commands that `segno-core` handles purely locally (e.g. offline playback) resolve immediately as [Outcome.Applied].
     */
    suspend fun press(bodyJson: String, once: Boolean = false): Outcome {
        val deferred = CompletableDeferred<Outcome>()
        mutex.withLock {
            if (closed) return Outcome.Failed(0, "closed")
            // Sample live position before position-dependent commands (Previous, Pause, Transfer, etc.).
            syncPositionLocked()
            val effects = try {
                handle.press(nowMono(), nowWall(), bodyJson)
            } catch (e: FfiException) {
                log("press invalid JSON: ${e.message}")
                return Outcome.Failed(400, "invalid_request")
            }
            val sendsHttp = effects.any { it is FfiEffect.SendCommand }
            if (sendsHttp) {
                stagedCallers.addLast(once to deferred)
            } else {
                deferred.complete(Outcome.Applied(latestLive, latestLive?.queue))
            }
            runEffects(effects)
        }
        return deferred.await()
    }

    /** Reports current playback position (ms) while playing. */
    fun reportPosition(positionMs: Long) {
        if (!isOnlineActive() && !isOfflineLocal()) return
        dispatch(FfiEvent.EnginePosition(positionMs.coerceAtLeast(0).toULong()))
    }

    /** Feeds the live audio engine position into `segno-core` while holding [mutex]. */
    private fun syncPositionLocked() {
        val p = player ?: return
        if (!handle.isOnlineActive() && !handle.isOfflineLocal()) return
        if (!p.state.value.playing) return
        val pos = p.positionMs().coerceAtLeast(0L).toULong()
        val effects = handle.handle(nowMono(), nowWall(), FfiEvent.EnginePosition(pos))
        runEffects(effects)
    }

    private suspend fun onPlayerState(st: HolderPlayerState) {
        val advanced = st.advances > lastAdvances
        val justFinished = st.finished && !lastFinished
        lastAdvances = st.advances
        lastFinished = st.finished
        if (!isOnlineActive() && !isOfflineLocal()) return
        if (advanced || justFinished) {
            mutex.withLock {
                if (closed) return@withLock
                // Only a natural gapless advance into the next track should suppress reloading in PlayNow.
                gaplessAutoAdvancedTo = if (advanced && !justFinished && st.songId != null) {
                    st.index to st.songId
                } else null
                try {
                    val effects = handle.handle(nowMono(), nowWall(), FfiEvent.EngineTrackEnded)
                    runEffects(effects)
                } finally {
                    gaplessAutoAdvancedTo = null
                }
            }
        } else if (st.playing) {
            mutex.withLock {
                if (closed) return@withLock
                val effects = handle.handle(nowMono(), nowWall(), FfiEvent.EnginePosition(st.positionMs.coerceAtLeast(0).toULong()))
                runEffects(effects)
            }
        }
    }

    private fun runEffects(effects: List<FfiEffect>) {
        val gen = generation
        // Apply LiveChanged first so latestLive and cached entries are current before Engine(PlayNow) runs.
        for (effect in effects) {
            if (effect is FfiEffect.LiveChanged) {
                applyLiveChanged(gen, effect.liveJson)
            }
        }
        for (effect in effects) {
            when (effect) {
                is FfiEffect.LiveChanged -> Unit
                FfiEffect.OpenWs -> onOpenWs()
                is FfiEffect.CloseWs -> onCloseWs(effect.code.toInt())
                FfiEffect.FetchLive -> launchFetchLive(gen)
                is FfiEffect.FetchQueue -> launchFetchQueue(gen, effect.queueId)
                is FfiEffect.SendCommand -> {
                    val staged = stagedCallers.removeFirstOrNull()
                    cmdQueue.addLast(
                        QueuedCommand(
                            bodyJson = effect.bodyJson,
                            drainsPatchFirst = drainsPatchBeforeCommand(effect.bodyJson),
                            once = staged?.first ?: false,
                            deferred = staged?.second,
                        )
                    )
                    drainHttp()
                }
                is FfiEffect.SendPlayback -> {
                    pendingPatch = effect.bodyJson
                    drainHttp()
                }
                is FfiEffect.UploadPlays -> launchUploadPlays(gen, effect.uploadId, effect.bodyJson)
                is FfiEffect.PersistOutbox -> {
                    if (outboxStorage != null) {
                        outboxChannel.trySend(effect.playsJson)
                    }
                }
                is FfiEffect.Engine -> applyEngineCommand(gen, effect.command)
                is FfiEffect.WakeAt -> scheduleWake(gen, effect.monotonicMs.toLong())
                FfiEffect.SignedOut -> {
                    cancelQueuedCommands()
                    onUnauthorized()
                }
                is FfiEffect.FetchColours, is FfiEffect.AccentChanged -> {
                    // Android manages window/album accents through AccentRepository & LibrarySync.
                }
            }
        }
    }

    private fun applyLiveChanged(gen: Long, liveJson: String) {
        val raw = runCatching { LiveCommands.json.decodeFromString(LiveSnapshot.serializer(), liveJson) }.getOrNull()
            ?: return
        val q = raw.queue
        var needsFetch = false
        val hydratedQueue = if (q != null) {
            if (q.entries != null) {
                queueEntries[q.id] = q.itemsVersion to q.entries
                q.hydrate(q.entries)
            } else {
                // Only hydrate slim `itemsOmitted` snapshots when our cached entries match `itemsVersion` exactly.
                val matching = queueEntries[q.id]?.takeIf { it.first == q.itemsVersion }?.second
                if (matching != null) {
                    q.hydrate(matching)
                } else {
                    if (q.itemsOmitted) needsFetch = true
                    q.hydrate(null)
                }
            }
        } else null
        val hydrated = raw.copy(queue = hydratedQueue)
        latestLive = hydrated
        // If another device took over playback while we held a locally paused queue in the engine,
        // stop and clear our local engine immediately so no stale track lingers.
        val remoteActive = hydrated.activePlayer != null && hydrated.activePlayer.deviceId != deviceId
        if (remoteActive && !handle.isOnlineActive() && !handle.isOfflineLocal()) {
            if (pendingPlay?.play == false) pendingPlay = null
            if (installedQueueKey != null) {
                installedQueueKey = null
                player?.stop()
            }
        } else if (!remoteActive && !handle.isOnlineActive() && !handle.isOfflineLocal()) {
            if (pendingPlay?.play == false &&
                (hydratedQueue == null || hydratedQueue.id != pendingPlay?.queueId || hydratedQueue.finished)
            ) {
                pendingPlay = null
            }
            if (hydratedQueue != null && !hydratedQueue.finished &&
                installedQueueKey == (hydratedQueue.id to hydratedQueue.itemsVersion)
            ) {
                val p = player
                if (p != null && p.state.value.index != hydratedQueue.resolvedIndex) {
                    p.jump(hydratedQueue.resolvedIndex, hydratedQueue.resolvedPositionMs)
                }
            }
        }
        store.apply(LiveInput.Updated(hydrated, monotonicMs()))
        onLiveChanged(hydrated)

        if (hydratedQueue != null) {
            if (needsFetch) {
                launchFetchQueue(gen, hydratedQueue.id)
            }
            val p = player
            if (p != null && handle.isOnlineActive()) {
                p.followRepeat(hydratedQueue.repeat)
                val cached = cachedQueues[hydratedQueue.id]
                if (cached != null && cached.queue.itemsVersion < hydratedQueue.itemsVersion) {
                    launchFetchQueue(gen, hydratedQueue.id)
                }
            }
        }
    }

    private fun applyEngineCommand(gen: Long, cmd: FfiEngineCommand) {
        val p = player
        when (cmd) {
            is FfiEngineCommand.PlayNow -> {
                queueFetchRetryJob?.cancel()
                queueFetchRetryJob = null
                queueFetchRetryAttempt = 0
                pendingPlay = null

                val posMs = cmd.positionMs.toLong()
                val liveQueue = latestLive?.queue
                val queueId = liveQueue?.id ?: return
                val targetIdx = cmd.index.toInt()
                val entryId = cmd.entryId.ifEmpty { null }

                if (p == null) {
                    // Retain the start request until the playback service attaches [HolderPlayer].
                    pendingPlay = PendingPlay(queueId, cmd.songId, entryId, targetIdx, posMs)
                    if (cachedQueues[queueId]?.songs?.containsKey(cmd.songId) != true) {
                        launchFetchQueue(gen, queueId)
                    }
                    return
                }

                val cur = p.state.value
                val sameInstalledQueue = installedQueueKey == (queueId to liveQueue.itemsVersion)
                // Only suppress reloading on a confirmed gapless auto-advance or our own missing-song jump echo
                // within the exact same installed queue version.
                if (sameInstalledQueue && posMs == 0L && cur.playing && cur.songId == cmd.songId && cur.index == targetIdx) {
                    if (gaplessAutoAdvancedTo == (targetIdx to cmd.songId)) {
                        return
                    }
                    if (reconciledInstall == (targetIdx to cmd.songId)) {
                        reconciledInstall = null
                        return
                    }
                }
                reconciledInstall = null

                val cached = cachedQueues[queueId]
                val hasExactEntries = liveQueue.entries != null ||
                    queueEntries[queueId]?.first == liveQueue.itemsVersion
                val canUseCached = cached != null && hasExactEntries && (
                    cached.songs.containsKey(cmd.songId) ||
                        handle.isOfflineLocal() ||
                        cached.queue.itemsVersion >= liveQueue.itemsVersion
                )
                if (canUseCached) {
                    // Same occurrence in the exact same installed queue (e.g. Previous at >3s or resuming a local pause):
                    // seek/play in place without rebuilding the ExoPlayer timeline.
                    if (sameInstalledQueue && cur.songId == cmd.songId && cur.index == targetIdx &&
                        cached.songs.containsKey(cmd.songId)
                    ) {
                        if (cur.playing) {
                            p.seek(posMs)
                        } else {
                            if (kotlin.math.abs(p.positionMs() - posMs) > 250L) p.seek(posMs)
                            p.play()
                        }
                        installedQueueFlow.value = queueId to ++installSeq
                    } else {
                        val entries = liveQueue.entries ?: queueEntries[queueId]?.second
                        val hydratedQ = liveQueue.hydrate(entries)
                        installAndReconcile(gen, p, QueueWithSongs(hydratedQ, cached.songs), targetIdx, cmd.songId, posMs)
                    }
                } else {
                    pendingPlay = PendingPlay(queueId, cmd.songId, entryId, targetIdx, posMs)
                    launchFetchQueue(gen, queueId)
                }
            }
            is FfiEngineCommand.Seek -> {
                val posMs = cmd.positionMs.toLong()
                val pending = pendingPlay
                if (pending != null) {
                    pending.positionMs = posMs
                } else {
                    p?.seek(posMs)
                }
            }
            FfiEngineCommand.Stop -> {
                val live = latestLive
                val remoteActive = live?.activePlayer != null && live.activePlayer.deviceId != deviceId
                val q = live?.queue
                val localQueueAlive = !remoteActive && q != null && !q.finished && !q.resolvedItems.isNullOrEmpty()
                val deferredLocalPause = localQueueAlive && pendingPlay?.queueId == q.id
                if (deferredLocalPause) {
                    pendingPlay = pendingPlay?.copy(play = false)
                } else {
                    pendingPlay = null
                    queueFetchRetryJob?.cancel()
                    queueFetchRetryJob = null
                    queueFetchRetryAttempt = 0
                }
                reconciledInstall = null
                pendingColdAdopt = null
                val keepPausedLocally = localQueueAlive && installedQueueKey != null && p?.state?.value?.finished != true
                if (handle.isOfflineLocal() || keepPausedLocally) {
                    // Keep the local queue and cursor intact when paused locally (online or offline),
                    // so DeepSleep keeps the foreground grace and Android Auto/resume keep the local copy.
                    p?.pause()
                } else if (!deferredLocalPause) {
                    installedQueueKey = null
                    p?.stop()
                }
            }
        }
    }

    private fun tryFulfillPendingPlay(gen: Long, p: HolderPlayer, pending: PendingPlay) {
        val cached = cachedQueues[pending.queueId]
        val liveQueue = latestLive?.queue?.takeIf { it.id == pending.queueId }
        val hasExactEntries = liveQueue == null || liveQueue.entries != null ||
            queueEntries[pending.queueId]?.first == liveQueue.itemsVersion
        if (cached != null && hasExactEntries) {
            pendingPlay = null
            val baseQ = if (liveQueue != null) {
                liveQueue.hydrate(liveQueue.entries ?: queueEntries[pending.queueId]?.second)
            } else {
                cached.queue
            }
            val idx = if (pending.play) resolvePendingIndex(baseQ, pending) else (liveQueue?.resolvedIndex ?: resolvePendingIndex(baseQ, pending))
            installAndReconcile(gen, p, QueueWithSongs(baseQ, cached.songs), idx, pending.songId, pending.positionMs, play = pending.play)
        } else {
            launchFetchQueue(gen, pending.queueId)
        }
    }

    private fun resolvePendingIndex(q: SegnoQueue, pending: PendingPlay): Int {
        if (pending.entryId != null) {
            q.entries?.indexOfFirst { it.entryId == pending.entryId }?.takeIf { it >= 0 }?.let { return it }
        }
        if (q.resolvedItems?.getOrNull(pending.targetIndex) == pending.songId) {
            return pending.targetIndex
        }
        return q.resolvedItems?.indexOfFirst { it == pending.songId }?.takeIf { it >= 0 }
            ?: q.resolvedIndex
    }

    private fun installAndReconcile(
        gen: Long,
        p: HolderPlayer,
        qws: QueueWithSongs,
        targetIdx: Int,
        expectedSongId: String,
        posMs: Long,
        play: Boolean = true,
    ) {
        val items = qws.queue.resolvedItems.orEmpty()
        // If cold-offline playback just handed over this exact queue & cursor while playing, adopt without restarting audio.
        val coldAdopt = pendingColdAdopt
        if (play && coldAdopt != null && coldAdopt.first == items && coldAdopt.second == targetIdx &&
            p.state.value.playing && p.state.value.songId == expectedSongId
        ) {
            pendingColdAdopt = null
            if (p.adopt(qws)) {
                installedQueueKey = qws.queue.id to qws.queue.itemsVersion
                installedQueueFlow.value = qws.queue.id to ++installSeq
                return
            }
        }
        pendingColdAdopt = null

        // Never jump backwards to an earlier song when the tail is missing (would loop forever and double-credit).
        val forwardPlayable = (targetIdx until items.size).firstOrNull { qws.songs.containsKey(items[it]) }
        val playableIdx = forwardPlayable
            ?: if (qws.queue.repeat == "all") (0 until targetIdx.coerceAtMost(items.size)).firstOrNull { qws.songs.containsKey(items[it]) } else null

        if (playableIdx == null) {
            if (handle.isOfflineLocal()) {
                p.pause()
                val effects = handle.press(nowMono(), nowWall(), """{"action":"pause"}""")
                runEffects(effects)
            } else if (handle.isOnlineActive()) {
                installedQueueKey = null
                p.stop()
                val effects = handle.press(nowMono(), nowWall(), """{"action":"pause"}""")
                runEffects(effects)
            }
            return
        }

        val effectivePos = if (playableIdx == targetIdx) posMs else 0L
        val installed = p.install(qws, playableIdx, effectivePos, play = play)
        if (!installed) {
            if (handle.isOnlineActive() || handle.isOfflineLocal()) {
                if (!handle.isOfflineLocal()) installedQueueKey = null
                val effects = handle.press(nowMono(), nowWall(), """{"action":"pause"}""")
                runEffects(effects)
            }
            return
        }
        installedQueueKey = qws.queue.id to qws.queue.itemsVersion
        installedQueueFlow.value = qws.queue.id to ++installSeq

        // If missing/unplayable song(s) forced skipping forward (online OR offline), reconcile Rust to the actual entry
        // before the next track completion so play attribution credits the real song, not the missing one.
        val actualIdx = p.state.value.index ?: playableIdx
        val actualSongId = p.state.value.songId ?: items[playableIdx]
        if ((actualIdx != targetIdx || actualSongId != expectedSongId) &&
            (handle.isOnlineActive() || handle.isOfflineLocal())
        ) {
            reconciledInstall = actualIdx to actualSongId
            val actualEntryId = qws.queue.entryIdAt(actualIdx)
            val jumpJson = buildJsonObject {
                put("action", "jump")
                actualEntryId?.let { put("entryId", it) }
                put("index", actualIdx)
                put("songId", actualSongId)
                put("positionMs", 0)
                put("targetHere", true)
            }.toString()
            val effects = handle.press(nowMono(), nowWall(), jumpJson)
            runEffects(effects)
        }
    }

    private fun drainHttp() {
        if (cmdInFlight || patchInFlight || closed) return
        val gen = generation
        // Never let Pause, Transfer, or queue-switching commands overtake a coalesced Seek PATCH.
        if (pendingPatch != null && cmdQueue.firstOrNull()?.drainsPatchFirst == true) {
            sendPendingPatch(gen)
            return
        }
        val nextCmd = cmdQueue.removeFirstOrNull()
        if (nextCmd != null) {
            cmdInFlight = true
            scope.launch {
                val answer = runCatching { transport.post(nextCmd.bodyJson, "live", "command", once = nextCmd.once) }.getOrNull()
                val outcome = answer?.let(LiveCommands::map) ?: Outcome.Failed(0, null)
                nextCmd.deferred?.complete(outcome)
                mutex.withLock {
                    if (closed || gen != generation) return@withLock
                    cmdInFlight = false
                    val event = if (answer != null && answer.status in 200..299) {
                        FfiEvent.CommandAnswered(answer.body, null)
                    } else {
                        FfiEvent.CommandAnswered(null, toApiError(answer))
                    }
                    val effects = handle.handle(nowMono(), nowWall(), event)
                    runEffects(effects)
                    drainHttp()
                }
            }
            return
        }
        if (pendingPatch != null) {
            sendPendingPatch(gen)
        }
    }

    private fun sendPendingPatch(gen: Long) {
        val patchBody = pendingPatch ?: return
        pendingPatch = null
        patchInFlight = true
        scope.launch {
            val answer = runCatching { transport.patch(patchBody, "live", "playback") }.getOrNull()
            mutex.withLock {
                if (closed || gen != generation) return@withLock
                patchInFlight = false
                val event = if (answer != null && answer.status in 200..299) {
                    FfiEvent.PlaybackAnswered(answer.body, null)
                } else {
                    FfiEvent.PlaybackAnswered(null, toApiError(answer))
                }
                val effects = handle.handle(nowMono(), nowWall(), event)
                runEffects(effects)
                drainHttp()
            }
        }
    }

    private fun launchFetchLive(gen: Long) {
        scope.launch {
            val answer = runCatching { transport.get("live") }.getOrNull()
            mutex.withLock {
                if (closed || gen != generation) return@withLock
                syncPositionLocked()
                val event = if (answer != null && answer.status in 200..299) {
                    FfiEvent.LiveFetched(answer.body, null)
                } else {
                    FfiEvent.LiveFetched(null, toApiError(answer))
                }
                val effects = handle.handle(nowMono(), nowWall(), event)
                runEffects(effects)
            }
        }
    }

    private fun launchFetchQueue(gen: Long, queueId: String) {
        if (!fetchingQueues.add(queueId)) return
        scope.launch {
            val fetched = runCatching { transport.queueWithSongs(queueId) }.getOrNull()
            mutex.withLock {
                fetchingQueues.remove(queueId)
                if (closed || gen != generation) return@withLock
                val answer = fetched?.first
                val qws = fetched?.second
                if (qws != null) {
                    queueFetchRetryAttempt = 0
                    queueFetchRetryJob?.cancel()
                    queueFetchRetryJob = null

                    val entries = qws.queue.entries
                    val hydrated = qws.queue.hydrate(entries ?: queueEntries[queueId]?.takeIf { it.first == qws.queue.itemsVersion }?.second)
                    hydrated.entries?.let { queueEntries[queueId] = hydrated.itemsVersion to it }
                    val updatedQws = QueueWithSongs(hydrated, qws.songs)
                    cachedQueues[queueId] = updatedQws

                    // Republish freshly fetched entries into the live snapshot & LiveStore when matching.
                    val curLive = latestLive
                    val curQ = curLive?.queue
                    if (curQ != null && curQ.id == queueId && hydrated.entries != null && hydrated.itemsVersion >= curQ.itemsVersion) {
                        val mergedQueue = curQ.copy(
                            itemsVersion = hydrated.itemsVersion,
                            entries = hydrated.entries,
                            itemsOmitted = false,
                        ).hydrate(hydrated.entries)
                        val updatedLive = curLive.copy(queue = mergedQueue)
                        latestLive = updatedLive
                        store.apply(LiveInput.Updated(updatedLive, monotonicMs()))
                        onLiveChanged(updatedLive)
                    }

                    // Flush deferred PlayNow if it was waiting on this queue's songs.
                    val pending = pendingPlay
                    val p = player
                    if (pending != null && pending.queueId == queueId && p != null) {
                        pendingPlay = null
                        val latestQ = latestLive?.queue?.takeIf { it.id == queueId }
                        val idx = if (pending.play) resolvePendingIndex(hydrated, pending) else (latestQ?.resolvedIndex ?: resolvePendingIndex(hydrated, pending))
                        installAndReconcile(gen, p, updatedQws, idx, pending.songId, pending.positionMs, play = pending.play)
                    } else if (handle.isOnlineActive() && latestLive?.queue?.id == queueId && p != null) {
                        if (p.adopt(updatedQws)) {
                            installedQueueKey = updatedQws.queue.id to updatedQws.queue.itemsVersion
                        }
                    }
                } else if (pendingPlay?.queueId == queueId && handle.isOnlineActive()) {
                    // Transient fetch failure while active: retain pendingPlay and retry with bounded backoff.
                    scheduleQueueFetchRetry(gen, queueId)
                }

                val event = if (answer != null && answer.status in 200..299) {
                    FfiEvent.QueueFetched(queueId, answer.body, null)
                } else {
                    FfiEvent.QueueFetched(queueId, null, toApiError(answer))
                }
                val effects = handle.handle(nowMono(), nowWall(), event)
                runEffects(effects)
            }
        }
    }

    private fun scheduleQueueFetchRetry(gen: Long, queueId: String) {
        queueFetchRetryJob?.cancel()
        val delayMs = (1_000L shl queueFetchRetryAttempt.coerceAtMost(4)).coerceAtMost(15_000L)
        queueFetchRetryAttempt++
        queueFetchRetryJob = scope.launch {
            delay(delayMs)
            mutex.withLock {
                if (closed || gen != generation) return@withLock
                if (pendingPlay?.queueId == queueId && handle.isOnlineActive()) {
                    launchFetchQueue(gen, queueId)
                }
            }
        }
    }

    private fun launchUploadPlays(gen: Long, uploadId: ULong, bodyJson: String) {
        scope.launch {
            val answer = runCatching { transport.plays(bodyJson) }.getOrNull()
            val acceptedIds = if (answer != null && answer.status in 200..299) {
                parseAcceptedIds(answer.body)
            } else null
            mutex.withLock {
                if (closed || gen != generation) return@withLock
                val event = if (acceptedIds != null) {
                    FfiEvent.PlaysUploaded(uploadId, acceptedIds, null)
                } else {
                    FfiEvent.PlaysUploaded(uploadId, null, toApiError(answer))
                }
                val effects = handle.handle(nowMono(), nowWall(), event)
                runEffects(effects)
            }
            if (!acceptedIds.isNullOrEmpty()) onPlaysAccepted()
        }
    }

    private fun scheduleWake(gen: Long, targetMonoMs: Long) {
        wakeJob?.cancel()
        val waitMs = (targetMonoMs - monotonicMs()).coerceAtLeast(0L)
        wakeJob = scope.launch {
            delay(waitMs)
            mutex.withLock {
                if (closed || gen != generation) return@withLock
                // Sample live engine position right before Time fires so heartbeats never carry stale cursors.
                syncPositionLocked()
                val effects = handle.handle(nowMono(), nowWall(), FfiEvent.Time)
                runEffects(effects)
            }
        }
    }

    private fun cancelQueuedCommands() {
        while (stagedCallers.isNotEmpty()) {
            stagedCallers.removeFirst().second.complete(Outcome.Failed(0, "cancelled"))
        }
        while (cmdQueue.isNotEmpty()) {
            cmdQueue.removeFirst().deferred?.complete(Outcome.Failed(0, "cancelled"))
        }
        pendingPatch = null
        cmdInFlight = false
        patchInFlight = false
    }

    private fun nowMono(): ULong = monotonicMs().coerceAtLeast(0L).toULong()
    private fun nowWall(): ULong = wallMs().coerceAtLeast(0L).toULong()

    companion object {
        private val DRAIN_PATCH_FIRST = setOf("pause", "transfer", "switch", "load", "new_queue")

        private fun drainsPatchBeforeCommand(bodyJson: String): Boolean =
            runCatching { (LiveCommands.json.parseToJsonElement(bodyJson) as? JsonObject)?.str("action") in DRAIN_PATCH_FIRST }
                .getOrDefault(false)

        private fun parseAcceptedIds(body: String): List<String>? {
            val obj = runCatching { LiveCommands.json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
            val arr = obj["accepted"] as? JsonArray ?: return emptyList()
            return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        }

        internal fun toApiError(answer: SegnoClient.ConnectAnswer?): FfiApiError {
            if (answer == null || answer.status == 0) return FfiApiError.Network
            val code = runCatching { (LiveCommands.json.parseToJsonElement(answer.body) as? JsonObject)?.str("code") }.getOrNull()
            return when (answer.status) {
                401 -> FfiApiError.Unauthorized
                404 -> FfiApiError.NotFound
                409 -> if (code == "not_active") FfiApiError.NotActive else FfiApiError.Conflict(code ?: "conflict")
                400, 422 -> FfiApiError.BadRequest(code ?: "bad_request")
                else -> FfiApiError.Network
            }
        }
    }
}
