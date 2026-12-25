package io.github.segno_app.android.connect

import io.github.segno_app.core.connect.HolderPlayer
import io.github.segno_app.core.connect.HolderPlayerState
import io.github.segno_app.core.model.Song
import io.github.segno_app.core.playback.AdvanceTracker
import io.github.segno_app.core.playback.PlaybackController
import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.playback.RepeatMode
import io.github.segno_app.core.queues.QueueWithSongs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The engine as the Connect holder drives it. Segno's items may hold songs this phone cannot play (missing): they are
 * left out of the engine, and [serverIndexes] maps each engine entry back to its index in Segno's list, so every write
 * and command speaks Segno's indices. Album runs and ReplayGain follow from each entry's album id (the queue's
 * `albumIds`, §2.15), as for any local queue. Main thread.
 */
class EngineHolderPlayer(
    private val controller: PlaybackController,
    scope: CoroutineScope,
    private val entryOf: (Song) -> QueueEntry,
) : HolderPlayer {
    private var serverIndexes: List<Int> = emptyList()
    private val mutable = MutableStateFlow(HolderPlayerState())
    /** The engine's own moves on at a song's end (§7.6 `cause: auto`/`repeat`). */
    private val advanceTracker = AdvanceTracker(controller.state.value)
    private var advances = 0L

    override val state: StateFlow<HolderPlayerState> = mutable
    override fun positionMs(): Long = controller.positionMs.coerceAtLeast(0)

    /** Android refused the playback service's foreground start (Media3's listener): this start can't really play. */
    private val refused = MutableStateFlow(false)
    fun foregroundRefused() { refused.value = true }

    /** Audio really runs (the engine's `isActuallyPlaying`), not just play requested; false when Android refused the start. */
    override suspend fun awaitAudio(timeoutMs: Long): Boolean = if (noAudioForTests) false else kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
        kotlinx.coroutines.flow.combine(controller.state, refused) { s, no -> if (no) false else if (s.isActuallyPlaying) true else null }
            .first { it != null }
    } == true

    init { scope.launch { controller.state.collect { publish() } } }

    private fun publish() {
        val s = controller.state.value
        if (advanceTracker.observe(s)) advances++
        mutable.value = HolderPlayerState(
            index = s.currentIndex?.let(serverIndexes::getOrNull), songId = s.currentEntry?.songId, playing = s.isPlaying,
            positionMs = controller.positionMs.coerceAtLeast(0), pauses = s.pauses, seeks = s.seeks, finished = s.status == FINISHED,
            advances = advances, repeatOne = s.repeatMode == RepeatMode.ONE)
    }

    override fun install(queue: QueueWithSongs, index: Int, positionMs: Long, play: Boolean): Boolean {
        refused.value = false
        val (entries, indexes) = entries(queue)
        if (entries.isEmpty()) return false
        val at = indexes.indexOfFirst { it >= index }.takeIf { it >= 0 } ?: indexes.lastIndex
        serverIndexes = indexes
        controller.setRepeatMode(repeatOf(queue.queue.repeat))
        controller.replaceQueue(entries, at, if (indexes[at] == index) positionMs.coerceAtLeast(0) else 0, play)
        publish()
        return true
    }

    override fun adopt(queue: QueueWithSongs): Boolean {
        val (entries, indexes) = entries(queue)
        if (entries.isEmpty()) return false
        controller.setRepeatMode(repeatOf(queue.queue.repeat))
        val current = controller.currentEntry
        val oldServer = controller.currentIndex?.let(serverIndexes::getOrNull)
        // The playing song goes on where it is: the same song nearest its old place keeps the entry (and the audio).
        val kept = current?.let { c -> entries.indices.filter { entries[it].songId == c.songId }
            .minByOrNull { kotlin.math.abs(indexes[it] - (oldServer ?: queue.queue.currentIndex)) } }
        if (current != null && kept != null) {
            val list = entries.toMutableList().also { it[kept] = current }
            serverIndexes = indexes
            if (controller.adoptQueue(list)) { publish(); return true }
        }
        // The current song is gone: Segno's current item, keeping play or pause.
        return install(queue, queue.queue.currentIndex, 0, controller.isPlaying)
    }

    override fun play() { if (controller.currentIndex == null) controller.play(0) else controller.play(); publish() }
    override fun pause() = controller.pause()
    override fun stop() { controller.clear(); serverIndexes = emptyList(); publish() }
    override fun seek(positionMs: Long) = controller.seek(positionMs.coerceAtLeast(0))
    override fun jump(index: Int, positionMs: Long) {
        val at = serverIndexes.indexOf(index).takeIf { it >= 0 } ?: serverIndexes.indexOfFirst { it >= index }.takeIf { it >= 0 } ?: return
        controller.seek(at, positionMs.coerceAtLeast(0))
    }
    override fun next(): Boolean {
        val index = controller.currentIndex ?: return false
        if (index + 1 >= controller.queue.size && controller.state.value.repeatMode != RepeatMode.ALL) return false
        controller.next(); return true
    }

    /** Segno's index of the engine entry [entryIndex] (the shown list), null when unknown. */
    fun serverIndexOf(entryIndex: Int): Int? = serverIndexes.getOrNull(entryIndex)
    fun songIdAt(entryIndex: Int): String? = controller.queue.getOrNull(entryIndex)?.songId

    /** Segno's `repeat` mode followed locally (a gapless player queues the next item itself, §2.15). */
    fun followRepeat(mode: String) = controller.setRepeatMode(repeatOf(mode))

    private fun entries(q: QueueWithSongs): Pair<List<QueueEntry>, List<Int>> {
        val items = q.queue.items.orEmpty()
        val present = items.indices.filter { q.songs.containsKey(items[it]) }
        return present.map { entryOf(q.songs.getValue(items[it])) } to present
    }

    private fun repeatOf(mode: String) = when (mode) { "all" -> RepeatMode.ALL; "one" -> RepeatMode.ONE; else -> RepeatMode.OFF }

    companion object {
        private const val FINISHED = "Finished"
        /** Device tests only: every routed start finds no audio (the `cannot_play` path without a real refusal). */
        @Volatile @androidx.annotation.VisibleForTesting var noAudioForTests = false
    }
}
