package io.github.segno_app.core.waveform

import kotlin.math.*

/**
 * One Voice's low tide, held still (AGENTS.md "Segno owns derived data": no waveform = the wavy placeholder, not
 * animated). Shown until the real waveform arrives, then unfolded from the playhead.
 */
object SeekPlaceholder {
    fun height(index: Int): Float = (7 + 2.8 * sin(index * .39) + .6 * sin(index * .83)).toFloat()

    fun unfold(index: Int, playhead: Float, arrival: Float, bars: Int = 44): Float {
        val head = (playhead * (bars - 1)).roundToInt()
        val distance = abs(index - head).toFloat() / (bars - 1)
        val p = ((arrival - distance * .5f) / .5f).coerceIn(0f, 1f)
        return 1 - (1 - p).pow(4)
    }
}
