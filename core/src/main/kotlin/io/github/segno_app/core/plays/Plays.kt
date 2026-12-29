package io.github.segno_app.core.plays

import io.github.segno_app.core.playback.BackgroundWorkPolicy
import io.github.segno_app.core.connectivity.ServerGate
import io.github.segno_app.core.io.atomicWrite
import io.github.segno_app.core.segno.SegnoError
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// ADR-015 §8: the plays outbox, `POST /plays` (§9.2) and its coordinator.

/**
 * One finished track waiting for `POST /plays` (§9.2, ADR-015 §8). [playId] is given once at [PlaysCoordinator.onPlay], kept
 * through every retry; [clientPlayedAt] is the wall-clock ms when PlayTracker's play threshold was reached; [accountKey] is the account that played it.
 */
@Serializable
data class PendingPlay(
    val playId: String,
    val accountKey: String,
    val songId: String,
    val clientPlayedAt: Long,
    val playedMs: Long,
    val queueId: String? = null,
    /** Connect §2.13: when the play started (wall-clock ms); Segno defaults to `clientPlayedAt − playedMs`. */
    val startedAt: Long? = null,
)

/** §9.2 `200` answer. */
@Serializable
data class PlaysAnswer(
    val accepted: Int = 0,
    val duplicates: Int = 0,
    val rejected: List<Rejected> = emptyList(),
    val acceptedIds: Set<String>? = null,
) {
    @Serializable data class Rejected(val playId: String, val code: String)
}

/** `POST /plays` for one account (`SegnoClient.plays`). Failures throw `SegnoError`. */
fun interface PlaysApi {
    suspend fun upload(clientNowMs: Long, plays: List<PendingPlay>): PlaysAnswer
}

/** Blocking persistence boundary (call off the main thread). */
interface PlaysStore {
    /** Adds [play] unless its `playId` is already there, then prunes. */
    fun record(play: PendingPlay, nowMs: Long)
    /** Prunes, then the oldest (by `clientPlayedAt`) [limit] plays of [accountKey]. */
    fun pending(accountKey: String, limit: Int, nowMs: Long): List<PendingPlay>
    fun remove(playIds: Set<String>)
}

object PlaysPolicy {
    const val MAX_ENTRIES = 500
    val MAX_AGE_MS: Long = TimeUnit.DAYS.toMillis(14)
    /** Used when `GET /server` publishes no `limits.playsPerUpload`. */
    const val DEFAULT_BATCH = 100

    /** Answered refusals of the same batch (4xx but `401`/`429`, or undecodable) before it is dropped. */
    const val MAX_REFUSALS = 3

    /** Retries within one flush round after a retryable failure: 1 s doubling, capped at 30 s, five of them (BAT-2c's round). */
    fun retryDelaysMs(): List<Long> = listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L)

    /** §9.2 limits: plays older than 14 days go, then the oldest beyond 500. Keeps the input's order. */
    fun prune(plays: List<PendingPlay>, nowMs: Long): List<PendingPlay> {
        val fresh = plays.filter { nowMs - it.clientPlayedAt <= MAX_AGE_MS }
        if (fresh.size <= MAX_ENTRIES) return fresh
        val keep = fresh.withIndex().sortedWith(compareBy({ it.value.clientPlayedAt }, { it.index }))
            .takeLast(MAX_ENTRIES).map { it.index }.toSet()
        return fresh.filterIndexed { i, _ -> i in keep }
    }
}

/**
 * `files/plays.json`: the ScrobbleOutbox pattern. One JSON file, replaced atomically with `fsync` on every change. A file
 * that is no JSON reads as empty; an entry that cannot be read costs only itself (the Mac's rule); a read I/O error throws
 * and the file stays unloaded, so a later save never replaces unsent plays. Blocking: call off the main thread.
 */
class PlaysOutbox(private val file: File) : PlaysStore {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private var entries: List<PendingPlay>? = null

    @Synchronized fun all(): List<PendingPlay> = loaded()

    @Synchronized override fun record(play: PendingPlay, nowMs: Long) {
        // A completion delivered twice, or a cancelled write that committed already, stays one entry.
        val current = loaded()
        if (current.none { it.playId == play.playId }) save(PlaysPolicy.prune(current + play, nowMs))
    }

    @Synchronized override fun pending(accountKey: String, limit: Int, nowMs: Long): List<PendingPlay> {
        val current = loaded()
        val pruned = PlaysPolicy.prune(current, nowMs)
        if (pruned.size != current.size) save(pruned)
        return pruned.withIndex().filter { it.value.accountKey == accountKey }
            .sortedWith(compareBy({ it.value.clientPlayedAt }, { it.index })).take(limit.coerceAtLeast(0)).map { it.value }
    }

    @Synchronized override fun remove(playIds: Set<String>) {
        val current = loaded()
        if (current.any { it.playId in playIds }) save(current.filterNot { it.playId in playIds })
    }

    private fun loaded(): List<PendingPlay> = entries ?: read().also { entries = it }

    private fun read(): List<PendingPlay> {
        if (!file.isFile) return emptyList()
        val text = file.readText()   // an I/O error throws: unreadable is not empty
        val items = try {
            (json.parseToJsonElement(text) as? JsonObject)?.get("entries") as? JsonArray
        } catch (_: Exception) { null } ?: return emptyList()
        return items.mapNotNull { item ->
            try { json.decodeFromJsonElement(PendingPlay.serializer(), item) } catch (_: Exception) { null }
        }
    }

    private fun save(value: List<PendingPlay>) {
        val body = buildJsonObject {
            put("schema", 1)
            put("entries", json.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(PendingPlay.serializer()), value))
        }
        atomicWrite(file, body.toString().toByteArray())
        entries = value
    }
}

/** One flush of an account's plays (the Mac's `PlaysOutbox.flush`). */
object PlaysUpload {
    sealed interface Result {
        /** Everything was answered; [accepted] is the sum of the answers' `accepted`. */
        data class Done(val accepted: Int) : Result
        /** No answer (network, timeout): the batch stays with the same ids. */
        data object RetryLater : Result
        /**
         * The server answered and refused the batch [playIds] (any status but `401`, or a `413` for a single play, or a
         * `2xx` that does not decode): it stays with the same ids. [status] is null for the undecodable answer.
         */
        data class Refused(val playIds: List<String>, val status: Int?) : Result {
            /** `5xx` and `429` say the server is busy or broken, not that this batch is wrong: they never drop it. */
            val batchIsWrong: Boolean get() = status == null || status in 400..499 && status != 429
        }
        /** A `401`: the plays stay, the session goes to NeedsLogin. */
        data object Unauthorized : Result
    }

    /**
     * Sends [accountKey]'s plays oldest first in batches of [batchSize] until none wait. A `200` removes the whole batch
     * (accepted, duplicates and rejected alike: a rejected play cannot succeed later). Every failure keeps the batch with
     * the same ids; only a `413` retries at once with half the batch (a single play that still gets `413` stays). A
     * storage error throws (the caller's storage retry); a removal that failed after a `200` just sends the batch again,
     * which the server counts as `duplicates` (§2.8: idempotent per `(deviceId, playId)`).
     */
    suspend fun flush(store: PlaysStore, api: PlaysApi, accountKey: String, batchSize: Int, nowMs: () -> Long): Result {
        var size = batchSize.coerceAtLeast(1)
        var accepted = 0
        val answered = HashSet<String>()
        while (true) {
            val batch = store.pending(accountKey, size, nowMs())
            // Nothing waits, or only plays this flush already delivered (a store that did not remove them).
            if (batch.isEmpty() || batch.all { it.playId in answered }) return Result.Done(accepted)
            val answer = try {
                api.upload(nowMs(), batch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SegnoError.Problem) {
                when {
                    e.status == 401 -> return Result.Unauthorized
                    e.status == 413 && batch.size > 1 -> { size = (batch.size / 2).coerceAtLeast(1); continue }
                    else -> return Result.Refused(batch.map { it.playId }, e.status)
                }
            } catch (_: SegnoError.Decoding) {
                return Result.Refused(batch.map { it.playId }, null)
            } catch (_: Exception) {
                return Result.RetryLater
            }
            val batchIds = batch.mapTo(HashSet()) { it.playId }
            val toRemove = answer.acceptedIds?.let { acc -> batchIds.filterTo(HashSet()) { it in acc } } ?: batchIds
            answered += batchIds
            accepted += answer.accepted
            if (toRemove.isNotEmpty()) store.remove(toRemove)
        }
    }
}

/**
 * [key] is the account; [answered] is whether `GET /server` answered in this run (until then plays are recorded and
 * wait); [batchSize] is `limits.playsPerUpload` (null: [PlaysPolicy.DEFAULT_BATCH]).
 */
class PlaysSession(
    val key: String,
    val api: PlaysApi,
    val answered: () -> Boolean = { true },
    val batchSize: () -> Int? = { null },
    val onUnauthorized: () -> Unit = {},
    val onAccepted: () -> Unit = {},
)

/**
 * ScrobbleCoordinator renamed, with the batch upload and no now-playing (ADR-015 §8). A play ([onPlay]) gets its own id,
 * is written to the outbox first, then sent in batches (oldest first, original times). Failed writes stay in memory until
 * persistence recovers. Call inputs on the single thread owning [scope]; [io] runs the blocking outbox calls and the upload.
 */
class PlaysCoordinator(
    private val scope: CoroutineScope,
    private val store: PlaysStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Retries within one round after a retryable failure (empty: one attempt per round). */
    private val retryDelays: List<Long> = PlaysPolicy.retryDelaysMs(),
    /**
     * BAT-2: while true (screen off and playing, [io.github.segno_app.core.playback.BackgroundWorkPolicy.quiet]) a play is
     * persisted at once but sent only with the next boundary ([flushBatch]), a play persisted within [batchPiggybackMs]
     * after one, or at the latest after [batchMaxMs]. Session changes and a returning network still send at once.
     */
    private val defersSubmissions: () -> Boolean = { false },
    private val batchMaxMs: Long = BackgroundWorkPolicy.SCROBBLE_BATCH_MS,
    private val batchPiggybackMs: Long = BackgroundWorkPolicy.SCROBBLE_PIGGYBACK_MS,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /**
     * BAT-2c: offline no upload is sent (the plays stay and go when the gate opens). After a failed round the shared backoff
     * decides when the outbox is tried again. Null: no gate.
     */
    private val gate: ServerGate? = null,
    /** One line when a refused batch is dropped (no ids, no account). */
    private val log: (String) -> Unit = {},
) {
    private val session = AtomicReference<PlaysSession?>(null)
    /**
     * An answered refusal is not a dead network. No retries in the round and no
     * [ServerGate.failed]; the outbox waits until [heldUntil] (one batch window), and after [PlaysPolicy.MAX_REFUSALS]
     * refusals of the same head batch that say the batch is wrong it is dropped, so newer plays are not blocked.
     */
    private var heldUntil: Long? = null
    private var holdTimer: Job? = null
    private var refusedHead: String? = null
    private var refusals = 0
    private var flushJob: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val persistWake = Channel<Unit>(Channel.CONFLATED)
    private var pendingWrites = emptyList<PendingPlay>()
    private var batchTimer: Job? = null
    private var lastBoundaryAt: Long? = null
    /** One request in flight: the sign-out flush and the flush worker never send at the same time. */
    private val sendLock = Mutex()
    /** Held while one pending write goes to disk (its commit and its bookkeeping together; OF-1e). */
    private val persistLock = Mutex()

    init {
        // Persistence keeps running while the network worker waits in a request or a retry delay.
        scope.launch {
            for (signal in persistWake) {
                withStorageRetries(persistWake) {
                    while (persistLock.withLock {
                        val entry = pendingWrites.firstOrNull() ?: return@withLock false
                        withContext(io) { store.record(entry, clock()) }
                        pendingWrites = pendingWrites.filterNot { it.playId == entry.playId }
                        true
                    }) Unit
                }
                flushOrBatch()
            }
        }
        // One consumer, alive while idle: a flush asked during a flush runs once more afterwards (the channel is conflated).
        scope.launch {
            for (signal in wake) {
                val current = session.get()
                flushJob = scope.launch { flush(current) }
                flushJob?.join()
            }
        }
    }

    /** Session change: in-flight work for the old session is cancelled, then pending plays are flushed. */
    fun setSession(value: PlaysSession?) {
        session.set(value)
        heldUntil = null; holdTimer?.cancel(); holdTimer = null; refusedHead = null; refusals = 0
        flushJob?.cancel(); flushJob = null
        if (pendingWrites.isNotEmpty()) persistWake.trySend(Unit)
        startFlush()
    }

    /**
     * Segno Connect §2.13: a play Segno could not see (offline mode, or the holder's writes were not getting through),
     * counted by [PlayTracker]; written to the outbox and uploaded on reconnect. Live plays are Segno's own.
     */
    fun onPlay(
        songId: String,
        playedMs: Long,
        startedAt: Long,
        endedAt: Long,
        queueId: String?,
        playId: String = java.util.UUID.randomUUID().toString(),
    ) {
        val current = session.get() ?: return
        val id = songId.trim().ifEmpty { return }
        val play = PendingPlay(playId, current.key, id, endedAt, playedMs.coerceAtLeast(0), queueId, startedAt)
        pendingWrites = PlaysPolicy.prune(pendingWrites + play, play.clientPlayedAt)
        persistWake.trySend(Unit)
    }

    /**
     * BAT-2: a boundary (`onSaved`: the local queue write at a track change, pause, stop, exit) just ran, or the screen came
     * on, or playback stopped: send the batched plays now, while the radio is up anyway.
     */
    fun flushBatch() {
        lastBoundaryAt = elapsedMs()
        batchTimer?.cancel(); batchTimer = null
        startFlush()
    }

    /** Connectivity returned (or the server's features became known): try now instead of waiting out a delay. */
    fun onNetworkAvailable() {
        if (pendingWrites.isNotEmpty()) persistWake.trySend(Unit)
        startFlush()
    }

    /**
     * Sign-out: one pass over the current session's plays while its login is still valid. No back-off waits: a
     * failure stops and the plays stay. The caller bounds the time.
     */
    suspend fun flushNow() {
        val current = session.get() ?: return
        flushJob?.cancelAndJoin()
        sendLock.withLock {
            if (session.get() !== current || !current.answered()) return
            // BAT-2c: only "no network" stops it, not a running backoff: sign-out is the user's one chance.
            if (gate != null && !gate.online) { gate.skipped(ServerGate.Kind.PLAYS); return }
            when (val result = upload(current)) {
                is PlaysUpload.Result.Done -> { gate?.reset(); if (result.accepted > 0) current.onAccepted() }
                PlaysUpload.Result.Unauthorized -> current.onUnauthorized()
                PlaysUpload.Result.RetryLater, is PlaysUpload.Result.Refused -> Unit
            }
        }
    }

    /** Persisted plays go out now, or wait for the batch (see [defersSubmissions]). */
    private fun flushOrBatch() {
        val boundary = lastBoundaryAt
        if (!defersSubmissions() || boundary != null && elapsedMs() - boundary <= batchPiggybackMs) { startFlush(); return }
        if (batchTimer?.isActive == true) return
        batchTimer = scope.launch { delay(batchMaxMs); batchTimer = null; startFlush() }
    }

    private fun startFlush() { wake.trySend(Unit) }

    private suspend fun upload(current: PlaysSession): PlaysUpload.Result = withContext(io) {
        PlaysUpload.flush(store, current.api, current.key, current.batchSize() ?: PlaysPolicy.DEFAULT_BATCH, clock)
    }

    private suspend fun flush(current: PlaysSession?) = withStorageRetries(wake) {
        // BAT-2c: a closed gate keeps the outbox and waits (no polling) until a network or the backoff's end opens it.
        var waited = false
        while (drain(current, waited) == Outcome.GATED) { gate?.awaitOpen() ?: return@withStorageRetries; waited = true }
    }

    private suspend fun withStorageRetries(signals: Channel<Unit>, operation: suspend () -> Unit) {
        for (attempt in 0..retryDelays.size) {
            try {
                operation()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // File open/write/sync/rename/read/remove failures are best effort: they never escape the app scope. The
                // work stays for the next wake.
                if (attempt == retryDelays.size) return
                withTimeoutOrNull(retryDelays[attempt]) { signals.receive() }
            }
        }
    }

    private suspend fun refused(result: PlaysUpload.Result.Refused) {
        if (result.batchIsWrong) {
            val head = result.playIds.firstOrNull()
            refusals = if (head == refusedHead) refusals + 1 else 1
            refusedHead = head
            if (refusals >= PlaysPolicy.MAX_REFUSALS) {
                withContext(io) { store.remove(result.playIds.toSet()) }
                log("plays: dropped a batch of ${result.playIds.size} the server refused $refusals times (status ${result.status ?: "undecodable"})")
                refusedHead = null; refusals = 0
                startFlush()   // the newer plays behind it go now
                return
            }
        }
        heldUntil = elapsedMs() + batchMaxMs
        holdTimer?.cancel()
        holdTimer = scope.launch { delay(batchMaxMs); heldUntil = null; holdTimer = null; startFlush() }
    }

    /** GATED (BAT-2c): not sent because the gate is closed; the plays stay and the flush waits for the gate. */
    private enum class Outcome { STOP, GATED }

    private suspend fun drain(current: PlaysSession?, waited: Boolean): Outcome = sendLock.withLock {
        if (current == null || session.get() !== current || !current.answered()) return@withLock Outcome.STOP
        if (withContext(io) { store.pending(current.key, 1, clock()) }.isEmpty()) return@withLock Outcome.STOP
        // A refused batch waits out its window; the hold timer wakes the flush.
        heldUntil?.let { if (elapsedMs() < it) return@withLock Outcome.STOP }
        if (gate != null) {
            if (!gate.online) { gate.skipped(ServerGate.Kind.PLAYS); return@withLock Outcome.GATED }
            if (!waited && !gate.isOpen()) return@withLock Outcome.GATED
        }
        for (attempt in 0..retryDelays.size) {
            if (attempt > 0 && gate?.isOpen() == false) return@withLock Outcome.GATED
            when (val result = upload(current)) {
                is PlaysUpload.Result.Done -> {
                    gate?.reset()
                    refusedHead = null; refusals = 0
                    if (result.accepted > 0) current.onAccepted()
                    return@withLock Outcome.STOP
                }
                PlaysUpload.Result.Unauthorized -> { current.onUnauthorized(); return@withLock Outcome.STOP }
                is PlaysUpload.Result.Refused -> { refused(result); return@withLock Outcome.STOP }
                PlaysUpload.Result.RetryLater -> {
                    // BAT-2c: a failed round (all retries, or the one attempt while backing off) starts the next backoff step.
                    if (gate != null && (attempt == retryDelays.size || !gate.retriesAllowed)) { gate.failed(); return@withLock Outcome.GATED }
                    if (attempt == retryDelays.size) return@withLock Outcome.STOP
                    withTimeoutOrNull(retryDelays[attempt]) { wake.receive() }
                }
            }
        }
        Outcome.STOP
    }
}
