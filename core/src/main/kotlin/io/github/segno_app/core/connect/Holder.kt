package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.Lease
import io.github.segno_app.core.queues.QueueWithSongs
import io.github.segno_app.core.queues.SegnoQueue
import io.github.segno_app.core.segno.SegnoClient
import io.github.segno_app.core.segno.ServerInfo
import io.github.segno_app.core.segno.str
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.math.abs

/**
 * What the holder sees of the local player (the engine). [pauses] and [seeks] count explicit pauses and seeks (user or
 * command), so a transient engine state while loading is never taken for a pause (prototype lesson 11, Mac v53/v17).
 */
data class HolderPlayerState(
    val index: Int? = null,
    val songId: String? = null,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val pauses: Long = 0,
    val seeks: Long = 0,
    /** Playback ran past the last item. */
    val finished: Boolean = false,
    /** Counts the player's own moves on at a song's end (the next item, a repeat-all wrap, a repeat-one restart). */
    val advances: Long = 0,
    /** Repeat one: a move on at the song's end restarts the same song (`cause: repeat`, §7.6). */
    val repeatOne: Boolean = false,
)

/** §7.6 `cause` of a `track` write (BP-CONN-36): why the current item changed. */
object TrackCause {
    /** The song ended and the player went on (repeat all included). */
    const val AUTO = "auto"
    /** By hand, here or carrying out a routed command. */
    const val NEXT = "next"
    const val PREVIOUS = "previous"
    const val JUMP = "jump"
    /** Repeat one started the same song again. */
    const val REPEAT = "repeat"
    /** The player re-reports the current item (after a takeover, play here or a lost write). */
    const val RESUME = "resume"
}

/** The local player as the holder drives it; the app adapts `PlaybackController`. Main thread. */
interface HolderPlayer {
    val state: StateFlow<HolderPlayerState>
    /**
     * The position now. [state] changes only with the engine's state (track, pause, seek), not while a song plays, so
     * every write reads this: Segno counts plays from the positions in the holder's writes (§2.13).
     */
    fun positionMs(): Long = state.value.positionMs
    /**
     * Puts [queue] (its songs resolved) in the player at [index] / [positionMs] and plays when [play]; the queue's
     * `repeat` and `albumIds` (gain runs) come with it. False: nothing of it is playable here.
     */
    fun install(queue: QueueWithSongs, index: Int, positionMs: Long, play: Boolean): Boolean
    /** Another list for the same queue (`items`, a conflict's `current`): the current song plays on where it is. */
    fun adopt(queue: QueueWithSongs): Boolean
    fun play()
    fun pause()
    /** Stops at once (lease gone); the player is emptied, the viewer shows the live state. */
    fun stop()
    fun seek(positionMs: Long)
    fun jump(index: Int, positionMs: Long)
    /** False at the last item (with repeat `all` the player wraps itself). */
    fun next(): Boolean
    /**
     * Waits until the player really produces audio (not just "play requested"), at most [timeoutMs]. False: it didn't
     * (a background start the system refused, audio focus denied, a load error).
     */
    suspend fun awaitAudio(timeoutMs: Long): Boolean = true
}

/** The holder's two calls: the playback write and reading a queue with its songs. [SegnoClient] implements both. */
interface HolderTransport {
    suspend fun playback(queueId: String, body: JsonObject, leaseId: String, version: Long?, commandId: String?, error: String?): SegnoClient.ConnectAnswer
    /** `GET /queues/{id}?include=songs`; null without an answer. */
    suspend fun queue(id: String): QueueWithSongs?
}

/** [HolderTransport] over the connected session's client ([client] null: no session, every call fails). */
fun holderTransport(client: () -> SegnoClient?): HolderTransport = object : HolderTransport {
    override suspend fun playback(queueId: String, body: JsonObject, leaseId: String, version: Long?, commandId: String?, error: String?) =
        client()?.connectPlayback(queueId, body, leaseId, version, commandId, error) ?: throw java.io.IOException("no session")
    override suspend fun queue(id: String): QueueWithSongs? = try {
        client()?.queue(id)
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
}

/**
 * Segno Connect §2.4 (holder rules) and §2.9: this phone's lease and its only writes. One start routine for every grant
 * path (a `play_here` answer, a routed `play`/`load`/`switch`/`takeover`). While playing a heartbeat every `renewMs`,
 * screen on or off. A pause is a paused write, which ends the lease (§7.9.4, BP-LEASE-03): the session stays as the
 * paused queue in the player ([pausedHere]), holds no lease and writes nothing; Segno keeps this phone as last player for
 * the resume window. Resuming is a `play` command whose fresh lease carries the session on ([resumeHeld]) or starts it again ([start], routed). `release`
 * only at the end of the queue, on quit and on sign-out, and for an old process's lease after a restart
 * ([releaseStaleLease], T2). Every write carries `If-Match`; `409 version_conflict` adopts `current`, `409 lease_lost`
 * stops. A `track` write says why the item changed (`cause`, §7.6).
 */
class HolderSession(
    private val scope: CoroutineScope,
    private val player: HolderPlayer,
    private val transport: HolderTransport,
    private val log: (String) -> Unit = {},
    /** The lease is gone (stop, lost, released): the host empties the player and shows the live state. */
    private val onEnded: (reason: String) -> Unit = {},
    /**
     * The end of the queue is being released (before the `finished` write goes out): Segno's DJ `switch` may
     * come straight back here, so the host keeps the foreground from now, also when the live view drops the lease first.
     */
    private val onFinishing: () -> Unit = {},
    /** A holder write was answered `401` (the device token is no longer valid). */
    private val onUnauthorized: () -> Unit = {},
    /** A monotonic clock in ms (virtual time in tests): how old the last accepted write is ([connectionBack]). */
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** §7.9.9 `connect.resultTimeoutMs` (`GET /server`): how long Segno waits for a routed command's result. */
    private val resultTimeoutMs: () -> Long = { ServerInfo.resultTimeoutMs(null) },
) {
    private inner class Held(val queueId: String, leaseId: String, var renewMs: Long, var version: Long?, var items: List<String>) {
        /** The lease this session writes with; null once a paused write ended it (BP-LEASE-03): nothing is written then. */
        var leaseId: String? = leaseId
        fun lease() = Lease(leaseId = leaseId, renewMs = renewMs)
        /** Segno accepted a write on this lease: its live view names this phone (before that a routed start is pending). */
        var confirmed = false
        /** When Segno last accepted a write on this lease (each one renews it, §7.9.4). */
        var acceptedAt = nowMs()
        /**
         * Paused here: its controls go to Segno as commands until a fresh lease plays it again. Set when the paused write
         * goes out (the live view may answer before the write does), so it holds while the lease is still ending too.
         */
        var paused = false
            set(value) { field = value; if (held === this) pausedFlow.value = value }
        /**
         * A paused write under [leaseId] has no answer yet: tried again until Segno answers it (§7.9.4). Playing again
         * ends that ([supersedePause]): the pause is then neither sent nor sent again, it would end the resume's lease.
         */
        var pauseUnanswered = false
            set(value) { field = value; if (held === this) pauseUnansweredFlow.value = value }
    }

    private val pausedFlow = MutableStateFlow(false)
    private val pauseUnansweredFlow = MutableStateFlow(false)
    /** The held queue is paused here (§7.9.4): this phone is its last player, the play target for the resume window. */
    val pausedHere: StateFlow<Boolean> = pausedFlow

    private var held: Held? = null
        set(value) { field = value; pausedFlow.value = value?.paused == true; pauseUnansweredFlow.value = value?.pauseUnanswered == true }
    private var observed = player.state.value
    private var heartbeat: Job? = null
    /**
     * A write that found no answer is tried again after [RETRY_MS] (then the regular
     * heartbeat), so one lost heartbeat does not let the lease run out (70 s, BP-LEASE-01) while the phone plays.
     */
    private var retry: Job? = null
    /** The [retry] job is still in its delay (cancelling it then cancels no write in flight). */
    private var retryWaiting = false
    /** Counts [cancelRetry]: a retry scheduled before it writes nothing. */
    private var retryGen = 0L
    private var retries = 0
    /** A routed command waiting for the write that carries it out (§2.9). */
    private var pendingCommand: String? = null
    /** Inside a command's own player changes (install, adopt, jump): nothing observed is a user act (§2.8). */
    private var executing = false
    /** The last write found no answer: a play that ends now was not seen by Segno (offline outbox, §2.13). */
    @Volatile var writesFailing = false
        private set
    /** One write at a time, each with the If-Match its predecessor's answer gave. */
    private val writes = Mutex()
    /** A write got lost (no answer): the next one is a track write, so Segno has this phone's song and state again. */
    private var resync = false
    /**
     * Every [start] and [stopped] counts; a start whose queue read comes back after a newer start or a stop
     * gives way (two quick album taps, a local start racing a routed one).
     */
    private var starts = 0L
    /** The queue a [start] is reading (no lease held yet): a stop naming another queue is not for it. */
    private var starting: String? = null
    /** The lease that [starting] start goes with: a stop naming another lease is not for it (§7.9.8). */
    private var startingLease: String? = null
    /** A routed start waits for audio; the player's changes meanwhile are written after it, not before. */
    private var awaiting = false
    /** Pause while a start reads its queue: the start installs paused. */
    private var pauseOnStart = false
    /** The cause of the next track change made by hand ([byHand], a routed `next`/`previous`/`jump`), until it shows. */
    private var handCause: String? = null
    /** The cause of the last track change Segno has not accepted yet: a re-report carries it, else `resume`. */
    private var unreported: String? = null

    /** A lease held or the paused queue in the player (§7.9.4): the player shows this session, not the live view. */
    val holding: Boolean get() = held != null
    /** The held session has a lease to write with (none once a paused write ended it, BP-LEASE-03). */
    val hasLease: Boolean get() = held?.leaseId != null
    /** Holds a lease and is not paused: its own controls act here (paused, they are commands, §7.9.4). */
    val leased: Boolean get() = held?.let { it.leaseId != null && !it.paused } == true
    /** A lease held or a start reading its queue: this phone acts on a lease (T2). */
    val busy: Boolean get() = held != null || starting != null
    val queueId: String? get() = held?.queueId
    /** The held queue's version and items as this phone last took them (the holder follows newer lists). */
    val version: Long? get() = held?.version
    val items: List<String>? get() = held?.items

    /**
     * A holder that missed its `stop` (paused in the background with the socket closed) learns from the live
     * view: another device holds the queue, or nobody does while this phone is not playing (its lease ran out). Only
     * once Segno confirmed this lease; a pending routed start still shows the old holder. The paused queue ([pausedHere])
     * holds no lease: it ends when another queue is live or another device holds this one, and follows a place Segno
     * moved it to itself ([queue]: the live queue, §7.9.5 `applied`).
     */
    fun reconcile(liveQueueId: String?, holderDeviceId: String?, me: String, queue: SegnoQueue? = null) {
        val h = held ?: return
        if (!h.confirmed) return
        // A start in flight replaces the held session anyway; the live view may already name its queue.
        if (starting != null) return
        val other = liveQueueId == h.queueId && holderDeviceId != null && holderDeviceId != me
        if (h.paused) {
            when {
                liveQueueId != h.queueId -> stopHeld(h, "another queue is live")
                other -> stopHeld(h, "another holder")
                holderDeviceId == null && queue != null -> followPaused(h, queue)
            }
            return
        }
        val lapsed = !player.state.value.playing && (liveQueueId != h.queueId || holderDeviceId == null)
        if (other) stopHeld(h, "another holder") else if (lapsed) stopHeld(h, "no lease")
    }

    /**
     * [reconcile] on the store's [live] view, only once it arrived on this connection: a view restored
     * from disk or left over from before the socket closed ([LiveState.catchingUp]) may predate this phone's own start.
     */
    fun reconcile(live: LiveState, me: String) {
        if (live.stale || live.catchingUp) return
        reconcile(live.queue?.id, live.queue?.lease?.deviceId, me, live.queue)
    }

    /**
     * The paused queue in a newer version of the same list: Segno moved its place itself (a `next`, `seek` or `jump`
     * sent while paused, §7.9.4): the paused player goes there, nothing is written. Another list is the [ListFollower]'s.
     */
    private fun followPaused(h: Held, q: SegnoQueue) {
        if (q.version <= (h.version ?: -1) || q.items != h.items) return
        h.version = q.version
        alignPaused(q)
    }

    /** The paused player at Segno's place for [q] (no write: a paused phone holds no lease). */
    private fun alignPaused(q: SegnoQueue) {
        val s = player.state.value
        val song = q.items?.getOrNull(q.currentIndex)
        val position = q.positionMsAt ?: q.positionMs
        executingDo {
            if (s.index != q.currentIndex || (song != null && s.songId != song)) player.jump(q.currentIndex, position)
            else if (abs(player.positionMs() - position) > PLACE_TOLERANCE_MS) player.seek(position)
        }
    }

    init {
        scope.launch { player.state.collect { s -> val before = observed; observed = s; if (!executing && !awaiting) observe(before, s) } }
    }

    /**
     * The one holder start (§2.7): [lease] for [queueId] granted by Segno; read the queue, put it in the player at
     * [index]/[positionMs] (the queue's own place when null) and play. [commandId] is confirmed on the first write.
     */
    suspend fun start(queueId: String, lease: Lease, index: Int? = null, positionMs: Long? = null, commandId: String? = null,
        known: SegnoQueue? = null,
        /** The player already plays these songs (offline music handed over at reconnect): adopt the queue, no restart. */
        continuing: Boolean = false,
        /** A routed start's last moment for audio, on [nowMs]'s clock ([commandDeadline]); null: from now. */
        audioDeadlineMs: Long? = null): Boolean {
        val deadline = audioDeadlineMs ?: commandDeadline(null, null)
        val leaseId = lease.leaseId ?: return false
        val gen = ++starts
        starting = queueId; startingLease = leaseId; pauseOnStart = false
        val overtaken = held?.takeIf { it.queueId == queueId && it.pauseUnanswered }?.also(::supersedePause)
        // A routed start's queue read ends with its deadline: a later start would play after Segno gave up on it.
        val fetched = try {
            if (commandId == null) transport.queue(queueId)
            else withTimeoutOrNull((deadline - nowMs()).coerceAtLeast(0)) { transport.queue(queueId) }
        } finally { if (gen == starts) { starting = null; startingLease = null } }
        if (gen != starts) { log("holder start queue=$queueId: a newer start or a stop came in meanwhile, dropped"); return false }
        if (fetched == null) {
            log("holder start: queue $queueId not read")
            // Nothing starts: the pause this start overtook still has to reach Segno.
            if (overtaken != null && held === overtaken && overtaken.paused && overtaken.leaseId != null) {
                overtaken.pauseUnanswered = true
                scheduleRetry(overtaken)
            }
            commandId?.let { failCommand(queueId, leaseId, it, "unreachable") }
            return false
        }
        val q = fetched.queue
        val at = (index ?: q.currentIndex).coerceIn(0, (q.items?.size ?: 1).coerceAtLeast(1) - 1)
        val pos = positionMs ?: (if (index == null) (known?.positionMsAt ?: q.positionMsAt ?: q.positionMs) else 0)
        held = Held(queueId, leaseId, lease.renewMs ?: DEFAULT_RENEW_MS, q.version, q.items.orEmpty())
        // An older session's lost write (or press) says nothing about this lease.
        cancelRetry(); writesFailing = false; resync = false; unreported = null; handCause = null
        log("holder start queue=$queueId index=$at pos=$pos lease=${leaseId.take(6)}")
        val play = !pauseOnStart.also { pauseOnStart = false }
        if (!play) log("holder start queue=$queueId: paused meanwhile, installed paused")
        val ok = executingDo { if (continuing) player.adopt(fetched) else player.install(fetched, at, pos, play = play) }
        val mine = held
        if (!ok) { commandId?.let { failCommand(queueId, leaseId, it, "song_unavailable") }; end("song_unavailable", mine); return false }
        // A routed start (takeover, load, switch, play with a lease) is confirmed only once audio really plays: Segno moves
        // the lease and stops the old holder on that confirmation. No audio in time (a background start Android refused,
        // focus denied, an error): `cannot_play`, so Segno drops the new lease and the old holder plays on (§7.9.9).
        // Measured from the command's arrival, so the queue read and the install count against Segno's wait (§7.9.9).
        val audioWaitMs = (deadline - nowMs()).coerceAtLeast(0)
        if (commandId != null && !continuing && play && !awaitingDo { player.awaitAudio(audioWaitMs) }) {
            val h = held
            if (h == null || h !== mine) return false
            log("holder start queue=$queueId: no audio within $audioWaitMs ms, cannot_play")
            failCommand(queueId, leaseId, commandId, CANNOT_PLAY)
            executingDo { player.stop() }
            end(CANNOT_PLAY, h)
            return false
        }
        if (held !== mine) return false // a newer start or a stop came in while this one waited
        pendingCommand = commandId
        // What the player really does now: a track change while it waited is a track write (a press by hand
        // meanwhile, else the player went on); a start that does not play (focus denied) is written paused, which ends
        // the lease (BP-LEASE-03), not playing without heartbeats.
        val now = player.state.value
        // Pinned to this start's session, as every holder write: queued behind a slow write, it is dropped
        // once a detach and the next session's start came in meanwhile.
        write(if (now.index != null && now.index != at) trackBody(now, takeHandCause() ?: TrackCause.AUTO)
            else stateBody(if (now.playing) "playing" else "paused"), mine ?: return false)
        if (held !== mine) return false
        startHeartbeat()
        return true
    }

    /**
     * A routed Play for the queue paused here is a routed start like the others: Segno's place is read, and it is
     * confirmed by audio only. Without a [lease] in the command, Segno has not seen the pause yet: the held one goes on.
     */
    suspend fun startPaused(lease: Lease?, commandId: String?, audioDeadlineMs: Long?): Boolean {
        val h = held ?: return false
        return start(h.queueId, lease ?: h.lease(), commandId = commandId, audioDeadlineMs = audioDeadlineMs)
    }

    /** The user paused while a start reads its queue (no session yet to pause): it installs paused. */
    fun pauseWhenStarted() { if (starting != null) pauseOnStart = true }

    /**
     * A `play_here` answer for the queue held here, whose current song the player has already (§7.9.4): the paused player
     * goes to Segno's place in [q] and plays on with the fresh [lease]. When it does not play (audio focus denied), that
     * is written paused, which ends the lease again (BP-LEASE-03).
     */
    fun resumeHeld(q: SegnoQueue, lease: Lease) {
        val h = held ?: return
        // Segno's version (a seek or repeat set elsewhere meanwhile) is the next write's If-Match.
        adoptLease(q.id, lease); atLeastVersion(q.version)
        if (h.paused) alignPaused(q)
        player.play()
        if (!player.state.value.playing) { h.paused = true; h.pauseUnanswered = true; launchWrite { pausedWrite(it) } }
    }

    /** [h] plays again: an older pause Segno has not answered is not sent (again), and its late answer changes nothing. */
    private fun supersedePause(h: Held) {
        if (!h.pauseUnanswered) return
        h.pauseUnanswered = false
        cancelRetry()
    }

    /** The lease of a routed command (§2.8 `lease`) or of a resume ([resumeHeld]): use it from now on. */
    fun adoptLease(queueId: String?, lease: Lease) {
        val h = held ?: return
        if (queueId != null && queueId != h.queueId) return
        supersedePause(h)
        lease.leaseId?.let { h.leaseId = it }
        lease.renewMs?.let { h.renewMs = it }
    }

    /**
     * The last moment a routed start may wait for audio, on this session's clock: Segno gives up on an unanswered
     * start 1 s after the command's `expiresAt` (§7.9.8, §7.9.9); the answer needs that second on its way back. Without
     * `expiresAt` and `serverTime`: `resultTimeoutMs` less [AUDIO_WAIT_SLACK_MS] from now.
     */
    fun commandDeadline(expiresAtMs: Long?, serverTimeMs: Long?): Long =
        if (expiresAtMs != null && serverTimeMs != null) nowMs() + (expiresAtMs - serverTimeMs)
        else nowMs() + resultTimeoutMs() - AUDIO_WAIT_SLACK_MS

    /**
     * The user's own Next, Previous or queue-row jump here while holding a lease ([leased]): the track change [move]
     * makes is written with [cause] (§7.6, BP-CONN-36). [move] returns whether the item changed; a refused move (Next
     * at the end) leaves no cause behind.
     */
    fun byHand(cause: String, move: () -> Boolean) {
        if (held == null) { move(); return }
        handCause = cause
        if (!move()) handCause = null
    }

    private fun takeHandCause(): String? = handCause.also { handCause = null }

    /**
     * The resume window of the paused queue held here is over (§7.9.7): this phone is no longer where Play goes, the
     * player is emptied and the live view shows.
     */
    fun windowOver() { held?.takeIf { it.paused }?.let { stopHeld(it, "resume window over") } }

    /**
     * Play without an answer from Segno while the paused queue is held here: the session ends without a write (it holds
     * no lease) and the player keeps the songs, which play on as the phone's own (handed over at reconnect, ADR-017).
     * False: nothing paused here.
     */
    fun letGo(): Boolean {
        val h = held?.takeIf { it.paused } ?: return false
        end("played offline", h)
        return true
    }

    // ---- what the player did (a local press, a command carried out, auto-advance) ----

    private fun observe(before: HolderPlayerState, s: HolderPlayerState) {
        val current = held ?: return
        // Paused here the phone holds no lease and writes nothing (§7.9.4); only playing again (with the fresh lease
        // of a resume) writes.
        if (current.paused) {
            if (!s.playing || before.playing) return
            // First of all: a place taken over just before (a seek) may come in the same state change.
            current.paused = false; supersedePause(current)
            launchWrite { h -> write(stateBody("playing"), h); if (held === h) startHeartbeat() }
            return
        }
        val advanced = s.advances != before.advances
        when {
            s.finished && !before.finished -> scope.launch { release(finished = true) }
            (s.index != before.index || advanced) && s.index != null -> {
                val cause = when {
                    advanced && s.index == before.index && s.repeatOne -> TrackCause.REPEAT
                    advanced -> TrackCause.AUTO
                    // A song skipped by the player itself (it failed) is the player going on too.
                    else -> takeHandCause() ?: TrackCause.AUTO
                }
                handCause = null
                unreported = cause
                launchWrite { h -> write(trackBody(s, cause), h) }
            }
            s.seeks != before.seeks -> { handCause = null; launchWrite { h -> write(body("seek") { put("positionMs", player.positionMs()) }, h) } }
            s.pauses != before.pauses && !s.playing -> { current.paused = true; current.pauseUnanswered = true; launchWrite { h -> pausedWrite(h) } }
            s.playing && !before.playing -> {
                launchWrite { h -> write(stateBody("playing"), h); if (held === h) startHeartbeat() } }
        }
    }

    /** The writes the player's own changes caused that have not been answered yet. */
    private val unanswered = MutableStateFlow(0)

    /** The write belongs to the session held now; queued behind the lock, it is dropped once that one ended. */
    private fun launchWrite(block: suspend (Held) -> Unit) {
        val h = held ?: return
        unanswered.value++
        scope.launch { try { block(h) } finally { unanswered.value-- } }
    }

    /**
     * Waits, at most [timeoutMs], until Segno has this phone's own changes (a queue row tapped
     * here is a local jump and a track write): a Play after it then resumes the tapped song, not Segno's older place.
     */
    suspend fun awaitWrites(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { unanswered.first { it == 0 }; writes.withLock { } }
    }

    /**
     * §7.9.4: this phone's own Play goes out only once its paused write is answered; a pause reaching Segno after the
     * Play would end the fresh lease. Waits, at most [PAUSE_ANSWER_WAIT_MS], until Segno answered the paused write (its
     * retries included) and no write is in flight; returns at once when nothing is paused here.
     */
    suspend fun awaitPauseAnswered() {
        if (held?.paused != true) return
        withTimeoutOrNull(PAUSE_ANSWER_WAIT_MS) { pauseUnansweredFlow.first { !it }; unanswered.first { it == 0 }; writes.withLock { } }
    }

    /** Pause (local or routed): a paused write, which ends the lease (§7.9.4, BP-LEASE-03); no more heartbeats. */
    private suspend fun pausedWrite(session: Held) {
        if (held !== session) return
        heartbeat?.cancel(); heartbeat = null; cancelRetry()
        // Queued behind a slow write, it is dropped once the phone plays again.
        writes.withLock { if (held === session && pauseRetrying(session)) writeLocked(stateBody("paused"), retry = true) }
    }

    /** A routed `load` of the queue this phone already holds, without a new lease: the held lease goes on. */
    suspend fun restartHeld(index: Int, positionMs: Long, commandId: String?, audioDeadlineMs: Long? = null): Boolean {
        val h = held ?: return false
        return start(h.queueId, h.lease(), index, positionMs, commandId, audioDeadlineMs = audioDeadlineMs)
    }

    /**
     * End of queue, quit, sign-out: `{state: stopped, release: true}` (with `finished` at the end); the lease is gone.
     * The paused queue held without a lease has nothing to release: it just ends.
     */
    suspend fun release(finished: Boolean = false) {
        val h = held ?: return
        heartbeat?.cancel(); heartbeat = null; cancelRetry()
        if (finished) onFinishing()
        if (h.leaseId != null) write(body("state") { put("state", "stopped"); put("release", true); if (finished) put("finished", true) }, h)
        if (held !== h) return
        held = null; log("holder released queue=${h.queueId} finished=$finished")
        end(if (finished) "finished" else "released", h)
    }

    /**
     * Sign-out or a session swap: ends the held session here at once (no lease, the player stopped) and returns
     * its release, `{state: stopped, release: true}`, to be sent through [ended], the ended session's own client: the
     * one behind this session's transport may already be the next session's, which would write to the old lease and
     * never release it. Null: nothing held. Its answer is only logged (a `401` is the ended session's, not this one's).
     * Without `If-Match` (optional for the holder, §7.6): a write that stepped the version just before
     * must not turn the release into a `version_conflict` that keeps the lease until it runs out. The paused queue held
     * without a lease ends with nothing to release (null).
     */
    fun detach(ended: HolderTransport): (suspend () -> Unit)? {
        // A start in flight is the ended session's too: its late read must not install or play under the
        // next session (or signed out), nor write through the next session's client.
        if (starting != null) log("holder start queue=$starting: the session ended, dropped")
        starts++; starting = null; startingLease = null; pauseOnStart = false
        val h = held ?: return null
        val leaseId = h.leaseId
        val body = body("state") { put("state", "stopped"); put("release", true) }
        stopHeld(h, "session ended")
        if (leaseId == null) return null
        return {
            val status = try { withTimeoutOrNull(WRITE_TIMEOUT_MS) { ended.playback(h.queueId, body, leaseId, null, null, null) }?.status }
                catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            log("holder release of the ended session queue=${h.queueId}: ${status ?: "no answer"}")
        }
    }

    /**
     * After a (re)start Segno may still name this phone the holder of a lease
     * its old process held; it is handed back on first contact instead of showing "playing here" until it runs out (70 s,
     * BP-LEASE-01). The decision reads this phone's own `GET /live` ([live]), the one view with the `leaseId` (§7.1; a
     * `live.updated` has none): [staleOwnLease] on it, with [playing] and [acted] read after the answer. The release
     * carries `If-Match` [firstVersion], the live queue's version in the first fresh view since the start: any grant
     * (a routed start keeps the `leaseId` and steps the version) or write since first contact makes it a
     * `version_conflict` and the lease stays. [firstVersion] counts only for [firstQueueId], the queue it came from: the
     * live queue switched since is left alone. Null: no answer (undecided, the next fresh view tries again);
     * else whether it released. Call it under the command lock.
     */
    suspend fun releaseStaleLease(live: suspend () -> LiveSnapshot?, me: String, firstQueueId: String, firstVersion: Long,
        playing: () -> Boolean, acted: () -> Boolean): Boolean? {
        val answer = withTimeoutOrNull(RELEASE_TIMEOUT_MS) { live() } ?: return null
        val q = staleOwnLease(LiveState(answer, catchingUp = false), me, busy, playing(), acted()) ?: return false
        if (q.id != firstQueueId) return false
        return releaseStale(q.id, q.lease?.leaseId ?: return false, firstVersion, q.positionMs)
    }

    /**
     * The release itself, as the Mac's quit (`{state: paused, release: true}`), at [positionMs], Segno's last recorded
     * place (the view's `positionMs`): nothing is credited and the album's point is set to the last confirmed
     * place (without it Segno would extrapolate, credit the gap and move the point). A 2 s timeout: one not answered leaves
     * the expiry to do it. Never while this session holds or starts. True: released.
     */
    internal suspend fun releaseStale(queueId: String, leaseId: String, version: Long, positionMs: Long): Boolean {
        if (busy) return false
        val body = body("state") { put("state", "paused"); put("positionMs", positionMs); put("release", true) }
        val status = try { withTimeoutOrNull(RELEASE_TIMEOUT_MS) { transport.playback(queueId, body, leaseId, version, null, null) }?.status }
            catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        log("holder: stale lease of queue=$queueId released after a restart: ${status ?: "no answer"}")
        return status in 200..299
    }

    /**
     * `queue.command stop` (or `lease_lost`): stop at once, no write; the lease is gone. [queueId]: the queue the stop
     * names (Segno names the queue whose lease went); a stop for another queue than the one held or being started is
     * not for this session. [leaseId] (§7.9.8): the lease the stop takes away; one this phone
     * neither holds nor starts with is an older lease's late stop and is ignored.
     */
    fun stopped(reason: String, queueId: String? = null, leaseId: String? = null) {
        // The held session and a start in flight are matched apart: a stop of the old queue or lease ends only
        // the held one, the routed start of the new one goes on.
        val forStart = starting != null && (queueId == null || queueId == starting) && (leaseId == null || leaseId == startingLease)
        val h = held
        val forHeld = h != null && (queueId == null || queueId == h.queueId) && (leaseId == null || leaseId == h.leaseId)
        if (!forStart && !forHeld) { if (h != null || starting != null) log("holder stop ($reason) for another queue or lease: ignored"); return }
        if (forStart) { starts++; starting = null; startingLease = null }
        if (forHeld) stopHeld(h!!, reason)
    }

    /** Ends the held session [h] (no write; the lease is gone); a start in flight is not touched. */
    private fun stopHeld(h: Held, reason: String) {
        if (held !== h) return
        log("holder stop: $reason")
        held = null; heartbeat?.cancel(); heartbeat = null; cancelRetry()
        executingDo { player.stop() }
        end(reason, h)
    }

    // ---- carrying out routed commands (§2.8) ----

    /**
     * next / previous / seek / jump / play / pause: like a local press; [commandId] rides on the write it causes, and a
     * track change it makes is written with [cause] (§7.6).
     */
    fun local(commandId: String?, cause: String? = null, action: () -> Any?) {
        val h = held ?: return
        pendingCommand = commandId
        handCause = cause
        // A refused move (`next` at the end) leaves no cause behind.
        if (action() == false) handCause = null
        // Nothing changed (already there): the command is confirmed on a heartbeat once the player had its say (§2.9).
        if (commandId != null) scope.launch { delay(CONFIRM_AFTER_MS); if (pendingCommand == commandId) write(heartbeatBody(), h) }
    }

    /**
     * A routed `jump` (§7.9.8). When it names a song this phone's list does not have at [index] (an edit not read yet,
     * such as Play Next just before the jump), the queue is read first, so the jump plays the item Segno has there.
     * The read ends with the command's [deadlineMs]; one that fails is answered `unreachable` and nothing moves, and a
     * pause meanwhile leaves the move to Segno (§7.9.4).
     */
    suspend fun jump(commandId: String?, index: Int, songId: String?, positionMs: Long, deadlineMs: Long? = null) {
        val h = held ?: return
        if (songId != null && h.items.getOrNull(index) != songId) {
            log("holder jump: another song at $index here, queue read first")
            val read = adoptItems(null, deadlineMs)
            if (held !== h) return
            if (!leased) { log("holder jump: paused meanwhile, left to Segno"); return }
            if (!read) {
                val leaseId = h.leaseId ?: return
                commandId?.let { failCommand(h.queueId, leaseId, it, "unreachable") }
                return
            }
        }
        local(commandId, TrackCause.JUMP) { player.jump(index, positionMs) }
    }

    /** §2.8 `version`: the queue version Segno wrote for a command; the next write's `If-Match` starts from it. */
    fun atLeastVersion(version: Long) { held?.let { h -> if ((h.version ?: 0) < version) h.version = version } }

    /** The §2.4 previous rule, locally: restart after 3 s or at the first item, else the previous item. */
    fun previous(commandId: String? = null) = local(commandId, TrackCause.PREVIOUS) {
        val s = player.state.value
        val index = s.index ?: 0
        // The position now; the state's is the one of its last change (the track start).
        if (player.positionMs() > PREVIOUS_RESTART_MS || index == 0) player.seek(0) else player.jump(index - 1, 0)
    }

    /**
     * `items` / a newer list: read it and keep the current song playing. `items` is a notice (§7.9.9): nothing is written
     * to answer it. Only when Segno's current song differs from the one playing does a track write say where this phone
     * is (§7.6); the paused queue held without a lease goes to Segno's place instead (§7.9.4). The read ends with
     * [deadlineMs] when given. True: this phone now has the list read; false: not read, or the session ended.
     */
    suspend fun adoptItems(minVersion: Long?, deadlineMs: Long? = null): Boolean {
        val h = held ?: return false
        val fetched = if (deadlineMs == null) transport.queue(h.queueId)
            else withTimeoutOrNull((deadlineMs - nowMs()).coerceAtLeast(0)) { transport.queue(h.queueId) }
        if (fetched == null || held !== h) return false
        if (minVersion != null && fetched.queue.version < minVersion) log("holder items: read v${fetched.queue.version} < v$minVersion")
        // Adopted inside the write lock, so a write in flight cannot answer an older version over it.
        writes.withLock {
            if (held !== h) return false
            // Items for a list this phone already has (its own edit's answer came first): nothing to adopt.
            val known = (h.version ?: -1) >= fetched.queue.version && h.items == fetched.queue.items.orEmpty()
            // As the Mac (HolderSession.heldQueueEmptied): nothing left to play (the last song removed,
            // here or elsewhere), or nothing of it playable: released as at the end of the queue.
            if (fetched.queue.items.isNullOrEmpty() || (!known && !adoptQueue(h, fetched))) {
                emptiedLocked(h, fetched.queue.version, null)
                return false
            }
            if (!differs(fetched.queue)) return true
            if (h.paused) alignPaused(fetched.queue)
            else writeLocked(trackBody(player.state.value, reportCause()), retry = true)
        }
        return held === h
    }

    /** Segno's current song is not the one this phone plays. */
    private fun differs(q: SegnoQueue): Boolean {
        val s = player.state.value
        val segnoSong = q.items?.getOrNull(q.currentIndex)
        return s.index != null && (s.index != q.currentIndex || (s.songId != null && segnoSong != null && s.songId != segnoSong))
    }

    /** False: nothing of [fetched] to play (an empty list, or no playable song in it); the player is left as it was. */
    private fun adoptQueue(h: Held, fetched: QueueWithSongs): Boolean {
        if (fetched.queue.items.isNullOrEmpty()) return false
        h.version = fetched.queue.version; h.items = fetched.queue.items.orEmpty()
        return executingDo { player.adopt(fetched) }
    }

    /**
     * The held queue has nothing left to play: as the Mac's `heldQueueEmptied` → `queueRanOut`
     * (HolderSession.swift:607-631), the player stops and `{state: stopped, release: true, finished: true}` hands the
     * lease back, as at the end of the queue (§2.4). Called under the write lock (no re-entry: the release is written
     * here with [writeLocked]). [commandId] rides on the release; set only for a session still held (a
     * stale call never overwrites a newer session's pending command).
     */
    private suspend fun emptiedLocked(h: Held, version: Long, commandId: String?) {
        if (held !== h) return
        // The paused queue held without a lease has nothing to hand back: it just ends.
        if (h.leaseId == null) { stopHeld(h, "nothing left to play"); return }
        commandId?.let { pendingCommand = it }
        log("holder: queue ${h.queueId} has nothing left to play, released as at its end")
        heartbeat?.cancel(); heartbeat = null; cancelRetry()
        executingDo { player.stop() }
        onFinishing()
        h.version = version; h.items = emptyList()
        // As release(): a version_conflict sends the release once more (releasing never adopts).
        writeLocked(body("state") { put("state", "stopped"); put("release", true); put("finished", true) }, retry = true)
        if (held !== h) return
        end("finished", h)
    }

    /** A routed command that cannot be carried out: the header with the reason on a heartbeat (§2.9). */
    private suspend fun failCommand(queueId: String, leaseId: String, commandId: String, reason: String) {
        log("command ${commandId.take(8)} failed here: $reason")
        // Segno answers a refusing write on a pending lease with 409 lease_lost (the lease is dropped): expected, not retried.
        try { withTimeoutOrNull(WRITE_TIMEOUT_MS) { transport.playback(queueId, heartbeatBody(), leaseId, held?.version, commandId, reason) } }
        catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }

    // ---- writes ----

    /**
     * The live socket reopened with a fresh view, or the default network became validated. A playing holder whose
     * last write found no answer, or whose last accepted write is [Held.renewMs] old, writes at once (well inside the
     * lease's 70 s) instead of waiting for the next retry or heartbeat. A paused write without an answer goes again at
     * once; once answered, this phone holds no lease and writes nothing (§7.9.4).
     */
    fun connectionBack(reason: String) {
        val h = held ?: return
        if (pauseRetrying(h) && starting == null) {
            // The paused write still has no answer: send it now (§7.9.4).
            log("holder: $reason, sending the pause again")
            cancelRetry()
            scope.launch { writes.withLock { if (held === h && pauseRetrying(h)) writeLocked(stateBody("paused"), retry = true) } }
            return
        }
        if (!stale(h)) return
        log("holder: $reason, writing now")
        cancelRetry()
        // Checked again inside the write lock: a write answered meanwhile (onAvailable, validated and the fresh
        // view come together), a pause, a new start or its wait for audio make it moot.
        scope.launch { writes.withLock { if (stale(h)) writeLocked(heartbeatBody(), retry = true) } }
    }

    /** [h] is held and playing (not waiting for a start's audio), and Segno may not have its lease renewed. */
    private fun stale(h: Held) = held === h && starting == null && !awaiting && player.state.value.playing &&
        (writesFailing || resync || nowMs() - h.acceptedAt >= h.renewMs)

    /**
     * A write found no answer: try again soon while playing ([RETRY_MS], then the regular heartbeat). An unanswered
     * paused write is tried again until Segno answers it ([RETRY_MS], then every last step), at most until the lease
     * it went with has run out (70 s after the last accepted write, BP-LEASE-01; Segno paused the queue then itself).
     */
    private fun scheduleRetry(h: Held) {
        if (held !== h) return
        if (pauseRetrying(h)) { schedulePauseRetry(h); return }
        val delayMs = RETRY_MS.getOrNull(retries) ?: return
        if (!player.state.value.playing) return
        retries++
        dropWaitingRetry()
        val gen = retryGen
        retryWaiting = true
        retry = scope.launch {
            delay(delayMs)
            retryWaiting = false
            // H4: through the one write lock; a write accepted meanwhile, a pause or the end made it moot.
            writes.withLock { if (gen == retryGen && held === h && player.state.value.playing) writeLocked(heartbeatBody(), retry = true) }
        }
    }

    private fun pauseRetrying(h: Held) = h.paused && h.pauseUnanswered && h.leaseId != null

    private fun schedulePauseRetry(h: Held) {
        val delayMs = RETRY_MS.getOrNull(retries) ?: RETRY_MS.last()
        if (nowMs() + delayMs - h.acceptedAt > LEASE_TTL_MS) {
            log("holder paused queue=${h.queueId}: no answer before the lease ran out, it ended")
            h.leaseId = null; h.pauseUnanswered = false
            return
        }
        retries++
        dropWaitingRetry()
        val gen = retryGen
        retryWaiting = true
        retry = scope.launch {
            delay(delayMs)
            retryWaiting = false
            writes.withLock { if (gen == retryGen && held === h && pauseRetrying(h)) writeLocked(stateBody("paused"), retry = true) }
        }
    }

    /** No more retries (a write was accepted, a pause, the end); a retry already writing finishes its write. */
    private fun cancelRetry() { retryGen++; retries = 0; dropWaitingRetry() }

    private fun dropWaitingRetry() { if (retryWaiting) retry?.cancel(); retryWaiting = false; retry = null }

    private fun startHeartbeat() {
        heartbeat?.cancel()
        val h = held ?: return
        heartbeat = scope.launch {
            while (isActive && held === h && player.state.value.playing) {
                delay(h.renewMs)
                if (held !== h || !player.state.value.playing) break
                write(heartbeatBody(), h)
            }
        }
    }

    /**
     * One holder write: serialized, so each carries the version its predecessor's answer gave. A lost write
     * (no answer) makes the next one a track write; a `version_conflict` adopts Segno's queue and sends the write again
     * once (a track write when Segno's song differs from the one playing), so a pause, a seek or the finished release
     * (L3) is never dropped.
     */
    private suspend fun write(body: JsonObject, session: Held) =
        writes.withLock { if (held === session) writeLocked(body, retry = true) }

    private suspend fun writeLocked(original: JsonObject, retry: Boolean) {
        val h = held ?: return
        // No lease (a paused write ended it, BP-LEASE-03): nothing is written until a fresh one comes.
        val sentLease = h.leaseId ?: return
        val releasing = original.str("kind") == "state" && original.str("state") == "stopped"
        val body = if (resync && !releasing && player.state.value.index != null) trackBody(player.state.value, reportCause()) else original
        // Any write that says `state: paused` ends the lease (§7.9.4), a track write after a lost one included.
        val pausing = body.str("state") == "paused"
        // From now on the live view may show the pause before its answer comes.
        if (pausing) { h.paused = true; h.pauseUnanswered = true }
        val commandId = pendingCommand.also { pendingCommand = null }
        // Bounded, so a write hung on a dead socket cannot hold the write lock past the lease's 70 s.
        val answer = try { withTimeoutOrNull(WRITE_TIMEOUT_MS) { transport.playback(h.queueId, body, sentLease, h.version, commandId, null) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        // A gateway error (Segno restarting behind the proxy) is no answer either: retried as a track write.
        if (answer == null || answer.status in 502..504) {
            // A replaced or ended session's lost write leaves the new session's state alone.
            if (held !== h) return
            writesFailing = true; resync = true; log("holder write ${body.str("kind")}: ${answer?.status ?: "no answer"}")
            commandId?.let { pendingCommand = it }
            if (!releasing) scheduleRetry(h)
            return
        }
        if (held !== h) return
        writesFailing = false
        val obj = try { LiveCommands.json.parseToJsonElement(answer.body) as? JsonObject } catch (_: Exception) { null }
        val conflict = answer.status == 409 && obj?.str("code") == "version_conflict"
        // The answer to a lease replaced meanwhile says nothing about the one held now.
        if (h.leaseId != sentLease && answer.status != 401) {
            if (conflict) commandId?.let { if (pendingCommand == null) pendingCommand = it }
            return
        }
        // The phone plays again since ([supersedePause]): the pause is not sent again.
        val superseded = pausing && !h.pauseUnanswered
        // A conflict is no answer to the pause yet: it goes again below.
        if (pausing && !conflict) h.pauseUnanswered = false
        when {
            answer.status in 200..299 -> {
                obj?.get("version")?.jsonPrimitive?.longOrNull?.let { h.version = it }
                h.acceptedAt = nowMs(); cancelRetry()
                if (body.str("kind") == "track") unreported = null
                val answeredLease = ((obj?.get("lease") as? JsonObject)?.get("leaseId") as? JsonPrimitive)?.contentOrNull
                when {
                    // §7.9.4, BP-LEASE-03: the paused write ended the lease (the answer has `lease: null`).
                    pausing && answeredLease == null -> {
                        log("holder paused queue=${h.queueId}: the lease ended")
                        h.leaseId = null; heartbeat?.cancel(); heartbeat = null
                        // Playing again meanwhile, but on no fresh lease: no lease, no playing. Segno has it paused.
                        if (!h.paused) { h.paused = true; executingDo { player.pause() } }
                    }
                    // H2 (Segno re-grants an expired lease to its own device's write): a new token in the answer is ours.
                    answeredLease != null && answeredLease != h.leaseId -> { log("holder: lease re-granted"); h.leaseId = answeredLease }
                }
                h.confirmed = true; resync = false
            }
            answer.status == 409 && obj?.str("code") == "lease_lost" -> { log("holder write ${body.str("kind")}: lease_lost")
                when {
                    // The lease ran out before the pause came, or an earlier try of it got through and only its answer was
                    // lost: ended either way, as by the pause (§7.9.4). Another holder shows in the live view ([reconcile]).
                    pausing && !superseded && h.confirmed -> h.leaseId = null
                    starting == null -> stopHeld(h, "lease_lost")
                }
            }
            conflict -> {
                // Segno wrote meanwhile (an offline-applied seek, next, edit, pause, a repeat set elsewhere): take its
                // queue, never re-send ours.
                log("holder write ${body.str("kind")}: version_conflict, adopting")
                // The re-read found no answer: the next write is a track write and carries the command.
                val fetched = withTimeoutOrNull(WRITE_TIMEOUT_MS) { transport.queue(h.queueId) }
                    ?: run { if (held !== h) return; resync = true; commandId?.let { pendingCommand = it }; if (!releasing) scheduleRetry(h); return }
                if (held !== h) return
                if (releasing) h.version = fetched.queue.version
                else {
                    if (!adoptQueue(h, fetched)) { emptiedLocked(h, fetched.queue.version, commandId); return }
                    // BP-CONN-23: a lease that ran out pauses the queue and clears the lease, no stop; so does a pause
                    // Segno applied while this phone was away (BP-LEASE-03). The write below goes again on this version
                    // with the old lease: an expired lease comes back, else lease_lost stops.
                    if (fetched.queue.state == "paused" && player.state.value.playing) log("holder: queue paused without our lease, sending again")
                }
                commandId?.let { if (pendingCommand == null) pendingCommand = it }
                // Playing again: its own write follows, naming the song when Segno has another.
                if (pausing && !h.pauseUnanswered) { resync = resync || differs(fetched.queue); return }
                // A conflicted heartbeat is sent again too: Segno renews the lease only on an accepted write.
                if (!retry) { if (pausing) scheduleRetry(h); return }
                writeLocked(if (!releasing && differs(fetched.queue)) trackBody(player.state.value, reportCause()) else body, retry = false)
            }
            answer.status == 401 -> { log("holder write ${body.str("kind")}: 401"); onUnauthorized() }
            else -> log("holder write ${body.str("kind")}: ${answer.status} ${obj?.str("code") ?: ""}")
        }
    }

    /** The holder [h] ended; a newer session that started meanwhile stays. */
    private fun end(reason: String, h: Held?) {
        if (held != null && held !== h) { log("holder end ($reason) of an older session: ignored"); return }
        held = null; heartbeat?.cancel(); heartbeat = null; cancelRetry(); handCause = null; onEnded(reason)
    }

    private inline fun <T> awaitingDo(block: () -> T): T {
        awaiting = true
        try { return block() } finally { awaiting = false; observed = player.state.value }
    }

    private inline fun <T> executingDo(block: () -> T): T {
        executing = true
        try { return block() } finally { executing = false; observed = player.state.value }
    }

    private fun body(kind: String, more: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject { put("kind", kind); more() }
    private fun heartbeatBody() = body("heartbeat") { put("positionMs", player.positionMs()) }
    private fun stateBody(state: String) = player.state.value.let { s ->
        // Only kind track moves or names the current item; Segno refuses a state write whose index differs.
        body("state") { put("state", state); put("positionMs", player.positionMs()) } }
    /** §7.6: a `track` write with its required [cause] (BP-CONN-36). */
    private fun trackBody(s: HolderPlayerState, cause: String) = body("track") {
        put("cause", cause)
        put("currentIndex", s.index ?: 0); s.songId?.let { put("songId", it) }; put("positionMs", player.positionMs()); put("state", if (s.playing) "playing" else "paused") }
    /** A re-report of the current item: the cause of a change Segno has not accepted yet, else `resume` (§7.6). */
    private fun reportCause() = unreported ?: TrackCause.RESUME

    companion object {
        const val DEFAULT_RENEW_MS = 30_000L
        const val PREVIOUS_RESTART_MS = 3_000L
        /**
         * A routed start without `expiresAt` waits for audio at most `resultTimeoutMs` minus this from its arrival, so
         * the answer's way back fits inside Segno's wait (§7.9.9).
         */
        private const val AUDIO_WAIT_SLACK_MS = 2_000L
        /** The paused player is moved to Segno's position only when they differ by more than this. */
        private const val PLACE_TOLERANCE_MS = 1_000L
        const val CANNOT_PLAY = "cannot_play"
        private const val CONFIRM_AFTER_MS = 300L
        /** The retries after a write without an answer; after them the regular heartbeat every `renewMs`. */
        private val RETRY_MS = longArrayOf(2_000L, 5_000L, 10_000L)
        /** A holder write (or a conflict's re-read) not answered by then is no answer and is retried. */
        private const val WRITE_TIMEOUT_MS = 5_000L
        /** BP-LEASE-01: a lease lasts this long after the last accepted write, with no grace. */
        private const val LEASE_TTL_MS = 70_000L
        /** A paused write, the queue read of a conflict and its one re-send, each bounded by [WRITE_TIMEOUT_MS]. */
        private const val PAUSE_ANSWER_WAIT_MS = 3 * WRITE_TIMEOUT_MS + 1_000L
        /** The stale lease's read and release hold the command lock at most this long each. */
        private const val RELEASE_TIMEOUT_MS = 2_000L
    }
}

/**
 * The first fresh view after a start (a `live.updated`, no `leaseId`) already shows whether Segno names
 * this phone ([me]) the holder of a playing live queue; only then is the phone's own `GET /live` ([staleOwnLease] on its
 * answer) worth it. Null: no lease of the old process to hand back, decided without a read.
 */
fun staleLeaseSuspect(first: LiveState, me: String): SegnoQueue? =
    first.queue?.takeIf { first.holder(me) && it.state == LiveState.PLAYING }

/**
 * Whether the first contact after a (re)start hands back a lease of the old process. Each fresh
 * view goes through [freshView] until [done]. The first records the suspect queue and its version ([staleLeaseSuspect];
 * the version is the release's `If-Match`), bound to its session's [C]. A later one keeps it only
 * while the view still shows this phone holding that queue as playing (a lease that comes back later is a new
 * grant, not the old process's). Main thread.
 */
class StaleLeaseGate<C : Any> {
    class Contact<C>(val commands: C, val queueId: String, val version: Long)
    /** Decided: nothing (more) to hand back, or handed back. */
    var done = false
    var first: Contact<C>? = null
        private set

    /** The first contact the own `GET /live` is (still) worth running for; null: nothing to do now. */
    fun freshView(view: LiveState, me: String, commands: C): Contact<C>? {
        if (done) return null
        val suspect = staleLeaseSuspect(view, me)
        val f = first
        if (suspect == null || (f != null && suspect.id != f.queueId)) { done = true; return null }
        return f ?: Contact(commands, suspect.id, suspect.version).also { first = it }
    }
}

/**
 * The live queue that Segno shows playing under this phone's lease ([me], `leaseId` shown to
 * the holder only, §7.1) although this phone acts on none: nothing held or starting ([busy]), the engine silent
 * ([playing]), and no command sent or received since the start ([acted]: the grant of a Play, a hand-over or a routed
 * start may be on its way to the holder). A paused queue has no lease (BP-LEASE-03). Only a fresh view
 * ([LiveState.catchingUp], [LiveState.stale]). Null: nothing to release.
 */
fun staleOwnLease(live: LiveState, me: String, busy: Boolean, playing: Boolean, acted: Boolean): SegnoQueue? {
    if (live.catchingUp || live.stale || busy || playing || acted || !live.holder(me)) return null
    return live.queue?.takeIf { it.state == LiveState.PLAYING && it.lease?.leaseId != null }
}

/**
 * Segno Connect §2.8: carries out `queue.command` for this phone. Expired commands (a replay after a reconnect) are
 * skipped; a routed command is never refused because of what this phone thinks about leases; a lease in the command
 * is adopted; nothing but `pause` pauses (load, switch, items, takeover keep or start playing).
 */
class HolderExecutor(
    private val session: HolderSession,
    private val player: HolderPlayer,
    private val log: (String) -> Unit = {},
) {
    suspend fun handle(c: QueueCommand, serverTimeMs: Long?) {
        // §7.9.8: an expired command (a replay after a reconnect) is ignored, stop included: it may be meant for an older
        // lease. A stop missed while the socket was closed is caught by reconcile on the fresh live view.
        if (c.expired(serverTimeMs)) { log("command ${c.action} ${c.commandId.take(8)}: expired, skipped"); return }
        log("command ${c.action} ${c.commandId.take(8)} from ${c.from?.deviceName ?: "?"} queue=${c.queueId}")
        // Paused here the phone holds no lease (§7.9.4): Segno applies a move itself and the paused player follows it.
        // One routed while the paused write was on its way is dropped, so the player and Segno stay on the same item.
        if (session.pausedHere.value && c.action in MOVES) { log("command ${c.action}: paused here, left to Segno"); return }
        // A routed start's audio wait counts from now, the command's arrival (§7.9.9).
        val deadline = session.commandDeadline(c.expiresAtMs, serverTimeMs)
        if (c.action == QueueCommand.PLAY && session.pausedHere.value && c.queueId != null && session.queueId == c.queueId) {
            if (!session.startPaused(c.lease, c.commandId, deadline)) log("play here: not started")
            return
        }
        // A start brings its lease itself, once the queue is read: one that fails leaves the held session as it is.
        if (c.action !in STARTS) c.lease?.let { session.adoptLease(c.queueId, it) }
        // A command that did not change the items (play, pause, next, …) still moved the version: take it (§2.8).
        if (c.action != QueueCommand.ITEMS && c.action !in STARTS) c.version?.let(session::atLeastVersion)
        val queueId = c.queueId
        when (c.action) {
            QueueCommand.STOP -> session.stopped(c.reason ?: "stop", c.queueId, c.leaseId)
            QueueCommand.PLAY -> when {
                session.holding && session.queueId == queueId && session.hasLease -> session.local(c.commandId) { player.play() }
                c.lease != null && queueId != null -> session.start(queueId, c.lease, commandId = c.commandId, audioDeadlineMs = deadline)
                else -> log("play without a lease for a queue not held here: ignored")
            }
            QueueCommand.PAUSE -> session.local(c.commandId) { player.pause() }
            QueueCommand.NEXT -> session.local(c.commandId, TrackCause.NEXT) { player.next() }
            QueueCommand.PREVIOUS -> session.previous(c.commandId)
            QueueCommand.SEEK -> session.local(c.commandId) { player.seek(c.positionMs ?: 0) }
            QueueCommand.JUMP -> session.jump(c.commandId, c.index ?: 0, c.songId, c.positionMs ?: 0, deadline)
            // A notice: read and follow it, nothing to confirm (§7.9.9).
            QueueCommand.ITEMS -> session.adoptItems(c.version)
            QueueCommand.LOAD, QueueCommand.SWITCH -> {
                val lease = c.lease
                when {
                    queueId != null && lease != null ->
                        session.start(queueId, lease, c.index ?: 0, c.positionMs ?: 0, c.commandId, audioDeadlineMs = deadline)
                    session.holding && (queueId == null || queueId == session.queueId) ->
                        session.restartHeld(c.index ?: 0, c.positionMs ?: 0, c.commandId, deadline)
                    else -> log("${c.action} without a lease for a queue not held here: ignored")
                }
            }
            QueueCommand.TAKEOVER -> {
                val lease = c.lease
                if (queueId == null || lease == null) { log("takeover without queue or lease: ignored"); return }
                session.start(queueId, lease, c.playback?.currentIndex, c.playback?.positionMs, c.commandId, audioDeadlineMs = deadline)
            }
            else -> log("unknown command ${c.action}: ignored")
        }
    }

    private companion object {
        /** The moves Segno applies itself to a paused queue (§7.9.4). */
        val MOVES = setOf(QueueCommand.NEXT, QueueCommand.PREVIOUS, QueueCommand.SEEK, QueueCommand.JUMP)
        /** Carried out by [HolderSession.start]. */
        val STARTS = setOf(QueueCommand.LOAD, QueueCommand.SWITCH, QueueCommand.TAKEOVER)
    }
}
