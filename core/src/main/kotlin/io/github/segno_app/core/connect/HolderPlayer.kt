package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.QueueWithSongs
import kotlinx.coroutines.flow.StateFlow

/** Observable state of the local audio engine used by [ConnectMachine]. */
data class HolderPlayerState(
    val index: Int? = null,
    val songId: String? = null,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val pauses: Long = 0,
    val seeks: Long = 0,
    val finished: Boolean = false,
    val advances: Long = 0,
    val repeatOne: Boolean = false,
)

/** Local audio player boundary driven by [ConnectMachine] (`EngineHolderPlayer` adapts `PlaybackController`). */
interface HolderPlayer {
    val state: StateFlow<HolderPlayerState>
    fun positionMs(): Long = state.value.positionMs
    fun install(queue: QueueWithSongs, index: Int, positionMs: Long, play: Boolean): Boolean
    fun adopt(queue: QueueWithSongs): Boolean
    fun play()
    fun pause()
    fun stop()
    fun seek(positionMs: Long)
    fun jump(index: Int, positionMs: Long)
    fun next(): Boolean
    fun followRepeat(mode: String) {}
    suspend fun awaitAudio(timeoutMs: Long): Boolean = true
}
