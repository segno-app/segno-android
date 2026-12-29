package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.QueueWithSongs
import io.github.segno_app.core.queues.SegnoQueueEntry
import io.github.segno_app.core.segno.SegnoClient
import io.github.segno_app.core.segno.str
import kotlinx.coroutines.*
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
 * and `PATCH /live/playback`) so Pause can never overtake Seek, manages the single wake timer,
 * hydrates slim `itemsOmitted` live snapshots, and drives [HolderPlayer] + play outbox uploads.
 */
class ConnectMachine(
    private val deviceId: String,
    private val scope: CoroutineScope,
    private val transport: ConnectTransport,
    private val store: LiveStore,
    private val outboxStorage: OutboxStorage? = null,
    private val policy: FfiPolicy = FfiPolicy.Mobile,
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
    private var closed = false
    private var generation = 0L

    // Cached queue entries (for hydrating `itemsOmitted: true`) and full QueueWithSongs (for playback).
    private val queueEntries = ConcurrentHashMap<String, List<SegnoQueueEntry>>()
    private val cachedQueues = ConcurrentHashMap<String, QueueWithSongs>()
    private val fetchingQueues = HashSet<String>()

    @Volatile var latestLive: LiveSnapshot? = null
        private set

    // Deferred PlayNow while fetching queue songs so playback starts cleanly once songs arrive.
    private data class PendingPlay(val queueId: String, val songId: String, var positionMs: Long)
    private var pendingPlay: PendingPlay? = null

    // Serialized HTTP mutation queues (POST /live/command + latest-wins PATCH /live/playback).
    private data class QueuedCommand(
        val bodyJson: String,
        val isPause: Boolean,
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
    private var lastObservedSongId: String? = null

    init {
        val entropy = ByteArray(16).also { SecureRandom().nextBytes(it) }
        handle = MachineHandle(deviceId, policy, entropy)
        outboxStorage?.load()?.takeIf { it.isNotBlank() }?.let { saved ->
            runCatching { handle.restoreOutbox(saved) }
                .onFailure { log("restoreOutbox ignored: ${it.javaClass.simpleName}") }
        }
    }

    /** Attaches or detaches the playback service's [HolderPlayer]. */
    fun attachPlayer(p: HolderPlayer?) {
        playerObserverJob?.cancel()
        playerObserverJob = null
        player = p
        if (p != null) {
            val initial = p.state.value
            lastAdvances = initial.advances
            lastFinished = initial.finished
            lastObservedSongId = initial.songId
            playerObserverJob = scope.launch {
                p.state.collect { st -> onPlayerState(st) }
            }
        }
    }

    /** Starts the state machine (emits initial WS/fetch effects). */
    fun start() {
        scope.launch {
            mutex.withLock {
                if (closed) return@withLock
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
                playerObserverJob?.cancel()
                pendingPlay = null
                cancelQueuedCommands()
                handle.close()
            }
        }
    }

    fun isOnlineActive(): Boolean = !closed && runCatching { handle.isOnlineActive() }.getOrDefault(false)
    fun isOfflineLocal(): Boolean = !closed && runCatching { handle.isOfflineLocal() }.getOrDefault(false)
    fun outputInhibited(): Boolean = !closed && runCatching { handle.outputInhibited() }.getOrDefault(false)

    fun cachedEntriesFor(queueId: String): List<SegnoQueueEntry>? = queueEntries[queueId]
    fun cachedQueueFor(queueId: String): QueueWithSongs? = cachedQueues[queueId]

    /** Delivers a host [FfiEvent] to `segno-core`. */
    fun dispatch(event: FfiEvent) {
        scope.launch {
            mutex.withLock {
                if (closed) return@withLock
                val effects = handle.handle(nowMono(), nowWall(), event)
                runEffects(effects)
            }
        }
    }

    fun foreground(visible: Boolean) = dispatch(FfiEvent.Foreground(visible))
    fun wsConnected() = dispatch(FfiEvent.WsConnected)
    fun wsDisconnected(explicitQuit: Boolean = false) = dispatch(FfiEvent.WsDisconnected(explicitQuit))
    fun wsFrame(envelopeJson: String) = dispatch(FfiEvent.WsFrame(envelopeJson))
    fun networkUp() = dispatch(FfiEvent.NetworkUp)
    fun slept() = dispatch(FfiEvent.Slept)
    fun pauseHere() = dispatch(FfiEvent.PauseHere)
    fun signOut() = dispatch(FfiEvent.SignOut)

    /**
     * Submits a Connect v2 `LiveCommand` JSON through `segno-core` and awaits its HTTP [Outcome].
     * Commands that `segno-core` handles purely locally (e.g. offline playback) resolve immediately as [Outcome.Applied].
     */
    suspend fun press(bodyJson: String, once: Boolean = false): Outcome {
        val deferred = CompletableDeferred<Outcome>()
        mutex.withLock {
            if (closed) return Outcome.Failed(0, "closed")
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

    private suspend fun onPlayerState(st: HolderPlayerState) {
        val advanced = st.advances > lastAdvances
        val justFinished = st.finished && !lastFinished
        lastAdvances = st.advances
        lastFinished = st.finished
        lastObservedSongId = st.songId
        if (!isOnlineActive() && !isOfflineLocal()) return
        if (advanced || justFinished) {
            mutex.withLock {
                if (closed) return@withLock
                val effects = handle.handle(nowMono(), nowWall(), FfiEvent.EngineTrackEnded)
                runEffects(effects)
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
                    val isPause = isPauseCommand(effect.bodyJson)
                    cmdQueue.addLast(
                        QueuedCommand(
                            bodyJson = effect.bodyJson,
                            isPause = isPause,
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
                    val storage = outboxStorage
                    if (storage != null) {
                        scope.launch(Dispatchers.IO) {
                            runCatching { storage.save(effect.playsJson) }
                                .onFailure { log("persist outbox failed: ${it.javaClass.simpleName}") }
                        }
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
        val hydratedQueue = if (q != null) {
            if (q.entries != null) {
                queueEntries[q.id] = q.entries
            }
            q.hydrate(queueEntries[q.id])
        } else null
        val hydrated = raw.copy(queue = hydratedQueue)
        latestLive = hydrated
        store.apply(LiveInput.Updated(hydrated, monotonicMs()))
        onLiveChanged(hydrated)

        // Follow repeat mode & queue list updates while actively playing this queue locally.
        val p = player
        if (p != null && hydratedQueue != null && handle.isOnlineActive()) {
            p.followRepeat(hydratedQueue.repeat)
            val cached = cachedQueues[hydratedQueue.id]
            if (cached != null && cached.queue.itemsVersion < hydratedQueue.itemsVersion) {
                launchFetchQueue(gen, hydratedQueue.id)
            }
        }
    }

    private fun applyEngineCommand(gen: Long, cmd: FfiEngineCommand) {
        val p = player ?: return
        when (cmd) {
            is FfiEngineCommand.PlayNow -> {
                // Cancel any earlier deferred PlayNow so a superseded track never loads over this one.
                pendingPlay = null
                val posMs = cmd.positionMs.toLong()
                val cur = p.state.value
                // If the engine already gaplessly advanced to this exact song at 0 ms, keep playing seamlessly.
                if (posMs == 0L && cur.playing && cur.songId == cmd.songId) {
                    return
                }
                val liveQueue = latestLive?.queue
                val queueId = liveQueue?.id
                if (queueId != null) {
                    val cached = cachedQueues[queueId]
                    val targetIdx = liveQueue.resolvedItems?.indexOfFirst { it == cmd.songId }?.takeIf { it >= 0 }
                        ?: liveQueue.resolvedIndex
                    if (cached != null && cached.songs.containsKey(cmd.songId)) {
                        val hydratedQ = liveQueue.hydrate(queueEntries[queueId])
                        val qws = QueueWithSongs(hydratedQ, cached.songs)
                        p.install(qws, targetIdx, posMs, play = true)
                    } else {
                        pendingPlay = PendingPlay(queueId, cmd.songId, posMs)
                        launchFetchQueue(gen, queueId)
                    }
                }
            }
            is FfiEngineCommand.Seek -> {
                val posMs = cmd.positionMs.toLong()
                val pending = pendingPlay
                if (pending != null) {
                    pending.positionMs = posMs
                } else {
                    p.seek(posMs)
                }
            }
            FfiEngineCommand.Stop -> {
                pendingPlay = null
                p.stop()
            }
        }
    }

    private fun drainHttp() {
        if (cmdInFlight || patchInFlight || closed) return
        val gen = generation
        // Never let a queued Pause overtake a coalesced Seek PATCH.
        if (pendingPatch != null && cmdQueue.firstOrNull()?.isPause == true) {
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
                    val hydrated = qws.queue.hydrate(queueEntries[queueId])
                    hydrated.entries?.let { queueEntries[queueId] = it }
                    val updatedQws = QueueWithSongs(hydrated, qws.songs)
                    cachedQueues[queueId] = updatedQws
                    // Flush deferred PlayNow if it was waiting on this queue's songs.
                    val pending = pendingPlay
                    if (pending != null && pending.queueId == queueId) {
                        pendingPlay = null
                        val idx = hydrated.resolvedItems?.indexOfFirst { it == pending.songId }?.takeIf { it >= 0 }
                            ?: hydrated.resolvedIndex
                        player?.install(updatedQws, idx, pending.positionMs, play = true)
                    } else if (handle.isOnlineActive() && latestLive?.queue?.id == queueId) {
                        player?.adopt(updatedQws)
                    }
                } else if (pendingPlay?.queueId == queueId) {
                    pendingPlay = null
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
        private fun isPauseCommand(bodyJson: String): Boolean =
            runCatching { (LiveCommands.json.parseToJsonElement(bodyJson) as? JsonObject)?.str("action") == "pause" }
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
