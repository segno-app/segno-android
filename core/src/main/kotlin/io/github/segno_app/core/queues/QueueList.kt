package io.github.segno_app.core.queues

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * For the Queues list: the last `GET /queues?fields=runs` a wake read got (DJ queues left out, §10.1), with the server
 * time of that read (`Segno-Server-Time`). Like [io.github.segno_app.core.sync.StationList]: a failed
 * read keeps the last answer. Written by the Connect host's wake read only, in memory: offline
 * the list shows what this process last read (no file).
 * [wallClockMs] is the phone's clock, used only for the time elapsed since a read ([serverNowMs]), never as a time of its own.
 */
class QueueList(private val wallClockMs: () -> Long = System::currentTimeMillis) {
    /** One read: [queues] in the server's order (last played first), [serverTimeMs]. */
    data class Snapshot(val queues: List<SegnoQueue>, val serverTimeMs: Long?)

    private val mutable = MutableStateFlow<Snapshot?>(null)
    /** Null until a read succeeded. */
    val snapshot: StateFlow<Snapshot?> = mutable.asStateFlow()
    private val mutableAnswers = MutableStateFlow(0)
    /** Counts the reads that got an answer, so the list can tell an answered wake from a failed one. */
    val answers: StateFlow<Int> = mutableAnswers.asStateFlow()
    /** The phone's clock when [Snapshot.serverTimeMs] arrived. */
    @Volatile private var receivedAtMs: Long? = null

    /** Records an answered read; a failed one is never recorded, so the last list stays. */
    fun update(queues: List<SegnoQueue>, serverTimeMs: Long?) {
        if (serverTimeMs != null) receivedAtMs = wallClockMs()
        mutable.value = Snapshot(queues, serverTimeMs ?: mutable.value?.serverTimeMs)
        mutableAnswers.value++
    }

    /** The server's now: the last read's server time plus the time since it arrived; null before any. */
    fun serverNowMs(): Long? {
        val server = mutable.value?.serverTimeMs ?: return null
        val at = receivedAtMs ?: return server
        return server + (wallClockMs() - at).coerceAtLeast(0)
    }

    /** Sign-out / another account: forget everything. */
    fun clear() { mutable.value = null; receivedAtMs = null }
}
