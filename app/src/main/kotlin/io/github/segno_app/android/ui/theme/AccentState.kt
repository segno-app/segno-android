package io.github.segno_app.android.ui.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.compositeOver
import io.github.segno_app.core.accent.*

fun ArtworkColor.composeColor() = Color(red.toFloat(), green.toFloat(), blue.toFloat())

/**
 * The colours a surface paints from one accent: Segno's palette (§6.7, design language §3) and the client's own opacities.
 * [raw] stand-alone glyphs and marks (stars, the waveform's played bars, the seek line); [text] any accent text; [fill] a
 * filled control (BP-ACC-03: Segno's `color`, or `raw` on grey covers) and [onAccent] the glyph, label or ring on it; [wash]
 * is [raw] at Segno's `washOpacity`, the selected states over a flat surface ([washOn] over moving content); [backdrop] and [strength] are
 * Segno's backdrop colour and factor, which every glow and tint opacity is multiplied by; [page] is the page dye's top.
 */
data class AccentState(val raw: Color, val fill: Color, val text: Color, val onAccent: Color, val wash: Color, val backdrop: Color, val strength: Float,
    val page: Color, val playerBackdrop: Boolean = false) {
    /** Page-dye middle stop, lerp(base, page, 0.55) (spec §3.2). */
    val pageMiddle: Color get() = srgbLerp(Base, page, 0.55f)
    /** Home's corner light and Now Playing's glow: [backdrop] at the client's opacity × [strength]. */
    val homeGlow: Float get() = OneVoice.HomeGlow * strength
    val playerGlow: Float get() = OneVoice.PlayerGlow * strength
    /** Material's `surfaceTint`: graphite tinted towards [backdrop] like the dock (.12 × [strength]). */
    val surface: Color get() = tinted(.12f)
    /** Graphite #15171A tinted towards [backdrop] by [opacity] × [strength] (the dock and rail capsule, `surfaceTint`). */
    fun tinted(opacity: Float): Color = srgbLerp(Graphite, backdrop, opacity * strength)
    /** The wash made opaque on [surface], for what floats over scrolling covers (design language §3: no cover shows through). */
    fun washOn(surface: Color): Color = wash.compositeOver(surface)

    companion object {
        /** The roles of [palette], without animation. */
        fun of(palette: AccentPalette, playerBackdrop: Boolean = false): AccentState {
            val raw = palette.raw.composeColor()
            val backdrop = palette.backdrop.composeColor()
            val strength = palette.backdropStrength.toFloat()
            return AccentState(raw, palette.fill.composeColor(), palette.text.composeColor(), palette.onAccent.composeColor(), raw.copy(alpha = palette.washOpacity.toFloat()),
                backdrop, strength, srgbLerp(DyeStart, backdrop, (if (playerBackdrop) OneVoice.PlayerDye else OneVoice.PageDye) * strength),
                playerBackdrop)
        }
    }
}

/** The page dye's dark end (spec §3.2) and the dock's graphite. */
private val DyeStart = Color(0xFF08090A)
private val Graphite = Color(0xFF15171A)

/**
 * The accent of the enclosing [AccentTheme], for what Material's `primary` (the `text` variant) must not paint: stand-alone
 * glyphs and marks (design language §3 `raw`: stars, spinners, progress bars, drop lines, checks), filled controls (`fill`)
 * with `onAccent` on them, and the selected-state wash.
 */
val LocalSegnoAccent = compositionLocalOf { NeutralPageAccent }

/**
 * The roles of a committed accent, cross-faded once from the previous one (spec §3.6, M6). Only the resolver decides
 * which accent that is; this never derives or substitutes a colour of its own.
 */
@Composable
fun rememberAccentState(palette: AccentPalette, playerBackdrop: Boolean = false, animate: Boolean = true): AccentState {
    val target = remember(palette, playerBackdrop) { AccentState.of(palette, playerBackdrop) }
    // MO-1: a page that has not shown its colour yet takes a new one without a tween ([animate] false).
    return rememberAccentTween(target, animate).value
}

/**
 * PF-13: the 450 ms cross-fade to [target] as a [State], read only where its value is read. The shell read the page accent's
 * animated colours itself, so every frame of its fade (an album page opening, Back) recomposed the whole shell and,
 * through the shell-wide Material theme (a static composition local), every page under it.
 */
@Composable
fun rememberAccentStateOf(target: AccentState): State<AccentState> = rememberAccentTween(target, animate = true)

/**
 * The one cross-fade behind both: every role moves by one 450 ms progress ([mix]), so `onAccent` steps from the old to
 * the new Segno value when the fill is halfway instead of fading against it (BP-ACC-03: white on a coloured fill, dark on
 * a grey one; a faded glyph would match the fill's brightness mid-way). A new target mid-fade starts from where it is.
 */
@Composable
private fun rememberAccentTween(target: AccentState, animate: Boolean): State<AccentState> {
    val progress = remember { Animatable(1f) }
    var from by remember { mutableStateOf(target) }
    var to by remember { mutableStateOf(target) }
    LaunchedEffect(target, animate) {
        if (target == to) { if (!animate) progress.snapTo(1f); return@LaunchedEffect }
        from = from.mix(to, progress.value)
        to = target
        progress.snapTo(0f)
        if (animate) progress.animateTo(1f, tween(450, easing = AccentEasing)) else progress.snapTo(1f)
    }
    val faded = remember { derivedStateOf { progress.value.let { if (it >= 1f) to else from.mix(to, it) } } }
    // Without a tween the target shows from this frame on, not one frame after the effect.
    val current = rememberUpdatedState(target)
    return if (animate) faded else current
}

private val AccentEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/**
 * Neutral page roles, used while a page's own colour is not ready past the 150 ms cap (spec M4): play button
 * #3A3D42 with a white icon, no dye or glow (strength 0), neutral text and wash. Never derived from artwork.
 */
internal val NeutralPageAccent = AccentState(raw = Color(0xFF3A3D42), fill = Color(0xFF3A3D42), text = Ink.primary.copy(alpha = .72f),
    onAccent = Color.White, wash = Color(0xFF1D2024), backdrop = Color(0xFF3A3D42), strength = 0f, page = DyeStart)

/**
 * Every role of this accent moved [fraction] of the way towards [to] (sRGB, the spec's lerp). `onAccent` is not faded: it
 * is this accent's until the fill is halfway, then [to]'s (a glyph fading against its fill vanishes mid-way).
 */
internal fun AccentState.mix(to: AccentState, fraction: Float) = AccentState(srgbLerp(raw, to.raw, fraction),
    srgbLerp(fill, to.fill, fraction), srgbLerp(text, to.text, fraction), if (fraction < .5f) onAccent else to.onAccent,
    srgbLerp(wash, to.wash, fraction), srgbLerp(backdrop, to.backdrop, fraction), strength + (to.strength - strength) * fraction, srgbLerp(page, to.page, fraction),
    to.playerBackdrop)

/** Spec §3.2 uses encoded sRGB channels; Compose lerp interpolates in OKLab. */
internal fun srgbLerp(start: Color, end: Color, fraction: Float): Color {
    val a = start.convert(ColorSpaces.Srgb)
    val b = end.convert(ColorSpaces.Srgb)
    fun mix(x: Float, y: Float) = x + (y - x) * fraction
    return Color(mix(a.red, b.red), mix(a.green, b.green), mix(a.blue, b.blue), mix(a.alpha, b.alpha))
}

/** The sign-in screen and the re-login sheet always wear the brand palette (§12), never an artwork-derived accent. */
internal val LoginAccent: AccentState = AccentState.of(io.github.segno_app.core.accent.AccentPalette.brand)
