package io.github.segno_app.core.accent

import kotlin.math.*

/**
 * Presentation values from the shared One Voice colour rules: the client's own opacities. Segno's palette (§6.7) gives the
 * colours; each backdrop opacity here is multiplied by the palette's `backdrop.strength` (design language §3).
 */
object OneVoice {
    const val PageDye = .24f
    const val PlayerDye = .28f
    const val HomeGlow = .30f
    const val HomeArtwork = .12f
    const val PlayerGlow = .14f
    const val PageFadeDp = 640f

    /**
     * The dock tint's opacity: .12, or .05 when the viewed album's accent clashes with the playing one (the courtesy guard).
     * Presentation, so it stays here: both `raw` colours must have OKLCh chroma > .04 and hues more than 45° apart (Segno's
     * `raw` keeps the cover colour's hue, and its chroma above .04); grey covers never trigger it.
     */
    fun dockTint(playback: AccentPalette, viewed: AccentPalette?): Float {
        if (viewed == null || viewed.raw == playback.raw) return .12f
        val (pc, ph) = chromaHue(playback.raw)
        val (vc, vh) = chromaHue(viewed.raw)
        val distance = abs(ph - vh).let { min(it, 360 - it) }
        return if (pc > .04 && vc > .04 && distance > 45) .05f else .12f
    }

    private fun chromaHue(c: ArtworkColor): Pair<Double, Double> {
        fun linear(v: Double) = if (v <= .04045) v / 12.92 else ((v + .055) / 1.055).pow(2.4)
        val r = linear(c.red); val g = linear(c.green); val b = linear(c.blue)
        val l = cbrt(.4122214708*r + .5363325363*g + .0514459929*b)
        val m = cbrt(.2119034982*r + .6806995451*g + .1073969566*b)
        val s = cbrt(.0883024619*r + .2817188376*g + .6299787005*b)
        val a = 1.9779984951*l - 2.4285922050*m + .4505937099*s
        val bb = .0259040371*l + .7827717662*m - .8086757660*s
        return hypot(a, bb) to atan2(bb, a) * 180 / PI
    }
}
