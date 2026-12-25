package io.github.segno_app.core.accent

import kotlin.math.roundToInt

/** Normalized sRGB components, independent of any UI toolkit. */
data class ArtworkColor(val red: Double, val green: Double, val blue: Double) {
    /** `#RRGGBB`, as Segno writes its colours. */
    val hex: String get() = listOf(red, green, blue).joinToString("", "#") { channel(it).toString(16).padStart(2, '0').uppercase() }

    companion object {
        /** `#RRGGBB`; null for anything else. */
        fun parse(value: String): ArtworkColor? {
            if (value.length != 7 || value[0] != '#' || !value.drop(1).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            val rgb = value.substring(1).toInt(16)
            return ArtworkColor((rgb shr 16 and 0xFF) / 255.0, (rgb shr 8 and 0xFF) / 255.0, (rgb and 0xFF) / 255.0)
        }
        private fun channel(value: Double) = (value.coerceIn(0.0, 1.0) * 255).roundToInt()
    }
}

/** §6.7 `kind`; `brand` is the app's brand colour (an object without a usable cover, or the server's fallback). */
enum class AccentKind { chromatic, tintedNeutral, neutral, brand }

/**
 * Segno's accent palette for a cover (§6.7 "Palette", version 2, BP-ACC-02, BP-ACC-03): every colour the app paints from a
 * cover, computed by Segno so the Mac and Android look the same (design language §3). The client chooses only opacities,
 * blur and layout: [raw] stand-alone glyphs and marks (stars, the waveform's played bars, the seek line), [text] any accent
 * text, [fill] a filled control with [onAccent] on it, [raw] at [washOpacity] behind text (selected states), [backdrop]
 * the dye and glows with the client's opacities × [backdropStrength]. [color] is the cover's colour itself (`color`).
 */
data class AccentPalette(
    val kind: AccentKind,
    val color: ArtworkColor,
    val raw: ArtworkColor,
    val text: ArtworkColor,
    val onAccent: ArtworkColor,
    val washOpacity: Double,
    val backdrop: ArtworkColor,
    val backdropStrength: Double,
) {
    /**
     * BP-ACC-03: the fill of a filled control (play buttons, the item sheet's main tile, switches, the
     * slider), which [onAccent] goes on. Segno's `color` for chromatic and brand covers, its `raw` for grey ones (which
     * Segno makes near-white with a dark [onAccent]); a choice between Segno's fields, never a colour of the app's own.
     */
    val fill: ArtworkColor get() = if (kind == AccentKind.neutral || kind == AccentKind.tintedNeutral) raw else color

    companion object {
        /**
         * The app's brand colour `#2B7A82` as Segno's palette has it (`GET /server` `accents.fallback`, Segno's `PaletteOf`, its
         * brand golden row since v0.32.0, BP-ACC-03):
         * only before a session and for a server that lists no `accents`; otherwise the server's own fallback is used.
         */
        val brand = AccentPalette(AccentKind.brand, ArtworkColor.parse("#2B7A82")!!, ArtworkColor.parse("#47949C")!!,
            ArtworkColor.parse("#68BEC7")!!, ArtworkColor.parse("#FFFFFF")!!, .16, ArtworkColor.parse("#3A7B82")!!, 1.0)
    }
}
