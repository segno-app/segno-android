package io.github.segno_app.core.sync

import io.github.segno_app.core.playback.*
import io.github.segno_app.core.queues.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the service publishes about the station (session extras `station`, `stationName`). */
data class StationState(val id: String? = null, val name: String? = null)

/** What a station command did; the service turns it into the UI's snackbar. */
sealed interface StationResult {
    data class Started(val station: String, val name: String) : StationResult
    /** "Nothing to play on <Name> right now" (the station load answers `nothing_to_play`). */
    data class NothingToPlay(val name: String) : StationResult
    /** "Could not start <Name>" (no answer, or any other failure of the station load). */
    data class CouldNotStart(val name: String) : StationResult
    /** Skip album went through: nothing is shown (as on the Mac). */
    data object Skipped : StationResult
    /** "Could not skip album". */
    data object CouldNotSkip : StationResult
    /** "“<Album>” won't play on <Name>", with Undo (`UNDO_DISLIKE` with [station] and [album]). */
    data class Disliked(val station: String, val stationName: String, val album: String, val albumName: String) : StationResult
    /** "Could not dislike <Album>". */
    data class CouldNotDislike(val albumName: String) : StationResult
    data object Undone : StationResult
    /** No station feeds the queue. */
    data object Unavailable : StationResult
}

/** AA-3: whether an Auto start request must call [QueueSync.expectStart] (it installs a new queue for playback). */
fun startRequestArmsGate(isForPlayback: Boolean, keepsPlayerQueue: Boolean) = isForPlayback && !keepsPlayerQueue

/**
 * The phone's local queue keeper, one per authenticated session, confined to the playback owner's dispatcher. Segno
 * Connect (API §7.9) owns the live queue, its leases, stations and refills; what stays here is
 * the phone's own copy for offline use (AA-3, BAT-2): restored paused at start while Segno cannot be reached, written at
 * every boundary and on the 15/60 s ticks, once more at exit; an Auto start's queue is held back until it plays. The
 * station marker of a copy is kept (a station queue copied for offline use keeps Shuffle and Repeat off, BP-CONN-40).
 */
class QueueSync(
    private val player: PlaybackController,
    private val parentScope: CoroutineScope,
    /** AA-3: the local copy of our queue, written at every boundary. */
    private val saveLocal: suspend (LocalQueueCopy) -> Unit = {},
    /** BAT-2: with the screen off there is no 15 s save, only the 60 s local copy; the boundaries still save at once. */
    private val screenOn: () -> Boolean = { true },
    /** Runs after each boundary's local write (the plays batch rides along with it). */
    private val onSaved: () -> Unit = {},
    /** QH-1: reads the local copy [saveLocal] wrote (the last one, also from before a restart); null when there is none. */
    private val loadLocal: suspend () -> LocalQueueCopy? = { null },
    /** ADR-015 §4: which of these songs a complete index has; null: not complete, nothing is filtered. */
    private val presentSongs: suspend (Collection<String>) -> Set<String>? = { null },
    /**
     * True while Segno Connect owns the queue. The engine is emptied then because the music went elsewhere (a
     * stop, a transfer, a lease that ran out) or is only viewed: the saved copy stays for the offline fallback, an empty
     * copy (which deletes it) is not written. An own clear while Connect is not active still empties it.
     */
    private val keepsCopyWhenEmptied: () -> Boolean = { false },
) : AutoCloseable {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

    private fun capture(): LocalQueueCopy = LocalQueueCopy.capture(player, station, stationName)

    private enum class Ownership { NONE, AWAITING_INITIAL, LOCAL }
    private fun keepsLocal() = ownership == Ownership.LOCAL
    private var ownership = Ownership.AWAITING_INITIAL
    private var observed = player.state.value
    private var scheduledSave: Job? = null
    // Every write (boundary, tick or exit) is serialized and stamped at capture; an older copy never overwrites a newer one.
    private val writeLock = Mutex()
    private var captureSequence = 0L
    private var localSequence = 0L
    private var pauseSavePending = false
    private var refresh: Job? = null
    private var lifecycleRefresh: Job? = null
    private var restoringRemote = false
    // AA-3: every queue the player gets is a new "generation" ([observeQueue]). An Auto start request tags the entries it
    // installs with its token ([expectStart]); exactly that generation is held back (no save) until the engine audibly
    // plays it; a failed or never-started request leaves the saved copy untouched.
    private class StartGate(val token: Long) { var installed = false }
    private var gate: StartGate? = null
    private var startWindow: Job? = null
    private var generation = 0L
    private var lastEntryIds: List<UUID> = player.queue.map { it.id }
    private val seenStartTokens = HashSet<Long>()
    private var heldGeneration: Long? = null
    /** The station a copied queue came from (kept while entries of that queue remain); null: a plain queue. */
    var station: String? = null
        private set
    var stationName: String? = null
        private set
    private val startStations = HashMap<Long, Pair<String, String?>>()
    private val mutableStationState = MutableStateFlow(StationState())

    /** The station marker as the session extras show it offline (online the live queue's is shown). */
    val stationState: StateFlow<StationState> = mutableStationState.asStateFlow()

    /** A station's queue is shown: Shuffle and Repeat stay off (BP-CONN-40). */
    val stationFeeds: Boolean get() = station != null

    /** Cache migration must wait for a successful initial lookup or an explicit local queue. */
    var initialQueueResolved = false
        private set

    init {
        scope.launch {
            player.state.collect { state ->
                val previous = observed
                observed = state
                observeQueue()
                if (restoringRemote) return@collect
                val queueChanged = previous.queue.map { it.id } != state.queue.map { it.id }
                if (holdsGate()) {
                    if (state.isActuallyPlaying) { heldGeneration = null; releaseGate(); pauseSavePending = false; cancelSaves(); takeOwnership(); scheduleSave(250) }
                    return@collect
                }
                when {
                    queueChanged -> { takeOwnership(); scheduleSave(if (state.isPlaying) 250 else 0, !state.isPlaying) }
                    previous.isPlaying != state.isPlaying -> {
                        if (state.isPlaying) { pauseSavePending = false; takeOwnership(); scheduleSave(500) }
                        else if (keepsLocal()) scheduleSave(0, true)
                    }
                    // BAT-2: a track change saves the new track (the copy is taken 500 ms later).
                    previous.currentIndex != state.currentIndex && state.isPlaying && keepsLocal() -> scheduleSave(500)
                }
            }
        }
        // Periodic position save while playing, every 15 s with the screen on only (BAT-2); quiet, every 60 s.
        scope.launch {
            var sinceLocalMs = 0L
            while (isActive) {
                delay(SAVE_TICK_MS)
                if (!keepsLocal() || !player.isPlaying) { sinceLocalMs = 0; continue }
                if (BackgroundWorkPolicy.periodicQueueSaves(screenOn())) { sinceLocalMs = 0; scheduleSave(0) }
                else {
                    sinceLocalMs += SAVE_TICK_MS
                    if (sinceLocalMs >= LOCAL_COPY_MS && !holdsGate() && !waitingForStart()) {
                        sinceLocalMs = 0
                        writeLocal(++captureSequence, capture(), boundary = false)
                    }
                }
            }
        }
        scheduleRefresh(250)
    }

    private fun publishStation() { mutableStationState.value = StationState(station, stationName) }

    /**
     * AA-3: call right before an Auto start request (empty voice query, playback resumption) hands the player a queue; returns the
     * token the request puts on the entries it installs. That queue is saved only once the engine is playing it.
     */
    fun expectStart(station: String? = null, name: String? = null): Long {
        val g = StartGate(nextStartToken())
        station?.let { startStations[g.token] = it to name }
        gate = g
        startWindow?.cancel()
        startWindow = scope.launch { do { delay(START_WINDOW_MS) } while (player.isPlaying); expireGate(g.token) }
        return g.token
    }
    private fun expireGate(token: Long) {
        if (gate?.token != token) return
        gate = null; startWindow = null
        if (holdsGate()) cancelSaves()
    }
    private fun releaseGate() { gate = null; startWindow?.cancel(); startWindow = null }
    private fun waitingForStart() = gate != null
    /** The one place that numbers queues: a change of the entry ids (or a new install token) is a new generation. */
    private fun observeQueue(): Boolean {
        val queue = player.queue
        val ids = queue.map { it.id }
        val installs = queue.mapNotNull { it.startToken }.filter { it !in seenStartTokens }.distinct()
        if (ids == lastEntryIds && installs.isEmpty()) return false
        val before = lastEntryIds.toHashSet()
        lastEntryIds = ids; generation++
        seenStartTokens += installs
        val (id, name) = when {
            installs.isNotEmpty() -> installs.firstNotNullOfOrNull { startStations.remove(it) } ?: (null to null)
            ids.any { it in before } -> station to stationName
            else -> null to null
        }
        setStation(id, name)
        if (installs.isNotEmpty()) {
            heldGeneration = generation
            gate?.takeIf { it.token in installs }?.installed = true
        } else {
            heldGeneration = null
            if (gate?.installed == true) releaseGate()
        }
        return true
    }
    private fun setStation(value: String?, name: String?) {
        val named = name.takeIf { value != null }
        if (value == station && named == stationName) return
        station = value; stationName = named
        publishStation()
    }

    private fun holdsGate(): Boolean { observeQueue(); return heldGeneration == generation }

    /** The app came to the front: a first lookup that could not run yet (playing, an Auto start pending) runs now. */
    fun cameToFront() = scheduleRefresh(250)
    fun scheduleRefresh(delayMs: Long = 0) {
        if (player.isPlaying) return
        lifecycleRefresh?.cancel(); refresh?.cancel(); refresh = null
        lifecycleRefresh = scope.launch { delay(delayMs); refreshLocal() }
    }

    /** "Play music"'s queue on a start request: after the first lookup, the player's queue; else [saved]. */
    suspend fun resumeQueue(playerQueue: () -> OwnQueue?, saved: suspend () -> OwnQueue?): OwnQueue? {
        refreshLocal()
        return playerQueue() ?: saved()
    }

    private suspend fun refreshLocal() { (refresh ?: startRefresh())?.join() }

    /** The first lookup is the local copy alone, restored paused into an empty player. Later ones have nothing. */
    private fun startRefresh(): Job? {
        if (player.isPlaying || pauseSavePending || waitingForStart()) return null
        if (ownership != Ownership.AWAITING_INITIAL) return null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val request = coroutineContext[Job]
            val local = if (player.queue.isEmpty()) try { loadLocal() } catch (e: CancellationException) { throw e } catch (_: Exception) { null } else null
            val present = local?.let { present(it) }
            ensureActive()
            if (refresh !== request) return@launch
            refresh = null
            if (ownership != Ownership.AWAITING_INITIAL) return@launch
            ownership = Ownership.NONE
            if (local != null && !player.isPlaying && !pauseSavePending && player.queue.isEmpty()) restoreLocal(local, present)
            initialQueueResolved = true
        }
        refresh = job
        job.invokeOnCompletion { if (refresh === job) refresh = null }
        job.start()
        return job
    }

    /**
     * The local copy restored paused into an empty player later than the first lookup (Segno went out of reach
     * while the phone only viewed another device). True when it was restored.
     */
    suspend fun restoreLocalCopy(): Boolean {
        if (player.isPlaying || player.queue.isNotEmpty() || waitingForStart()) return false
        val local = try { loadLocal() } catch (e: CancellationException) { throw e } catch (_: Exception) { null } ?: return false
        val present = present(local)
        if (player.isPlaying || player.queue.isNotEmpty() || waitingForStart()) return false
        refresh?.cancel(); refresh = null
        restoreLocal(local, present)
        initialQueueResolved = true
        return player.queue.isNotEmpty()
    }

    private suspend fun present(copy: LocalQueueCopy): Set<String>? =
        try { presentSongs(copy.entries.map { it.songId }) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun restoreLocal(copy: LocalQueueCopy, present: Set<String>?) {
        val own = copy.toOwnQueue(present) ?: return
        releaseGate()
        restoringRemote = true
        try { player.replaceQueue(own.entries, own.currentIndex, own.positionMs, false) }
        finally { observed = player.state.value; restoringRemote = false }
        observeQueue(); setStation(own.station, own.stationName)
        takeOwnership()
        // A filtered restore writes nothing back while the player is idle (a wrong index cannot shorten the copy).
        if (own.entries.size == copy.entries.size) scheduleSave(0, pauseBoundary = true)
    }

    private fun takeOwnership() {
        initialQueueResolved = true
        ownership = Ownership.LOCAL
        refresh?.cancel(); refresh = null
    }
    private fun scheduleSave(delayMs: Long, pauseBoundary: Boolean = false) {
        if (!keepsLocal() || holdsGate()) return
        if (pauseBoundary) pauseSavePending = true
        scheduledSave?.cancel()
        scheduledSave = scope.launch {
            delay(delayMs)
            if (!keepsLocal() || holdsGate() || !pauseBoundary && !player.isPlaying) return@launch
            writeLocal(++captureSequence, capture())
            if (pauseBoundary) pauseSavePending = false
        }
    }
    /** [boundary] false: the quiet 60 s copy, no `onSaved`. */
    private suspend fun writeLocal(sequence: Long, local: LocalQueueCopy, boundary: Boolean = true) = writeLock.withLock {
        if (sequence > localSequence) {
            localSequence = sequence
            if (!(local.isEmpty && keepsCopyWhenEmptied())) try { saveLocal(local) } catch (e: CancellationException) { throw e } catch (_: Exception) { }
            if (boundary) try { onSaved() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }
    private fun cancelSaves() { scheduledSave?.cancel(); pauseSavePending = false }

    /** Freeze before releasing the engine. Caller supplies an application-lifetime scope for exit I/O. */
    fun terminationSave(): (suspend () -> Unit)? {
        if (!keepsLocal() || holdsGate()) return null
        val local = capture()
        val sequence = ++captureSequence
        cancelSaves()
        return { try { writeLocal(sequence, local) } catch (e: CancellationException) { throw e } catch (_: Exception) { } }
    }

    override fun close() { scope.cancel() }

    companion object {
        const val START_WINDOW_MS = 60_000L
        const val SAVE_TICK_MS = 15_000L
        const val LOCAL_COPY_MS = 60_000L
        // Start tokens are unique for the whole process (sign-out/re-login recreates the keeper while the player keeps its
        // tagged queue). Seeded from a secure random value, then strictly increasing.
        private val startTokens = java.util.concurrent.atomic.AtomicLong(java.security.SecureRandom().nextLong() ushr 2)
        private fun nextStartToken(): Long = startTokens.incrementAndGet()
    }
}
