package io.github.segno_app.core.waveform

/** Each drawn bar preserves the strongest bucket in its interval, including narrow transients. */
fun resampleWaveform(peaks: List<Float>, bars: Int): List<Float> {
    require(bars > 0)
    if (peaks.isEmpty()) return List(bars) { 0f }
    return List(bars) { i ->
        val start = i * peaks.size / bars
        val end = ((i + 1) * peaks.size / bars).coerceAtLeast(start + 1).coerceAtMost(peaks.size)
        peaks.subList(start, end).maxOrNull()!!.coerceIn(0f, 1f)
    }
}

/**
 * "Power curve v^3": bar height = linear value cubed, so the top end of loud, compressed music shows
 * differences. Draw-time only: Segno's 200-bucket envelope (§6.6) stays linear. No normalisation, no floor.
 * Cubing is monotonic, so the strongest bucket per bar stays the strongest after the curve.
 */
fun waveformBarHeight(linear: Float): Float {
    val v = linear.coerceIn(0f, 1f)
    return v * v * v
}

/** The bars the seek bar draws, 0..1 each: [resampleWaveform] followed by [waveformBarHeight]. */
fun waveformBars(peaks: List<Float>, bars: Int): List<Float> = resampleWaveform(peaks, bars).map(::waveformBarHeight)
