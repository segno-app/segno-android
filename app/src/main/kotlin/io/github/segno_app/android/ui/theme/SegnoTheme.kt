package io.github.segno_app.android.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import io.github.segno_app.core.accent.AccentPalette

/** The neutral surfaces by height (spec §3.1): the scheme's surface slots below, and what paints them directly. */
val SurfaceLow = Color(0xFF131518)
val SurfaceHigh = Color(0xFF1A1C20)
val SurfaceHighest = Color(0xFF22252A)

/**
 * The fixed, neutral part of the Material scheme (spec §3.1). Every accent slot (primary, secondary, tertiary, their
 * containers, surface tint) comes from an [AccentState] through [withAccent], so no surface picks up brand gold or
 * Material's default lavender through a component default (FX-5 item 1 addendum).
 */
internal fun segnoColorScheme(accent: AccentState): ColorScheme = darkColorScheme(
    background = Base, onBackground = Ink.primary,
    surface = Color(0xFF121417), onSurface = Ink.primary, onSurfaceVariant = Ink.secondaryOpaque,
    surfaceVariant = SurfaceHigh, surfaceDim = Base, surfaceBright = SurfaceHighest,
    surfaceContainerLowest = Base, surfaceContainerLow = SurfaceLow, surfaceContainer = Color(0xFF121417),
    surfaceContainerHigh = SurfaceHigh, surfaceContainerHighest = SurfaceHighest,
    inverseSurface = Ink.primary, inverseOnSurface = Base,
    outline = Color.White.copy(alpha = .22f), outlineVariant = Color.White.copy(alpha = .09f), scrim = Color.Black,
    error = Danger, onError = Color(0xFF2A0B08), errorContainer = Color(0xFF3A1714), onErrorContainer = Color(0xFFF2B8B3),
).withAccent(accent)

/**
 * All accent slots of the scheme from one accent's palette (design language §3): `primary` (and secondary, tertiary, the
 * fixed roles) are Segno's `text`, since most Material components read `primary` for text, and the `on*` of those is
 * black at 82 % (`text` is always a light tone: ≥ 7 : 1 on the base, BP-ACC-02). `primaryContainer` is the filled control
 * (BP-ACC-03 `fill`) with `onAccent` on it; the secondary and tertiary containers are the wash (tonal buttons, selected
 * chips) with primary ink. The app's own filled controls (play buttons, switches, the slider) take `fill` and `onAccent` from
 * [LocalSegnoAccent], and stand-alone marks (progress, stars) `raw`. `inversePrimary` is `text` too (the snackbar action).
 */
internal fun ColorScheme.withAccent(accent: AccentState): ColorScheme {
    val onText = OnLightAccent
    return copy(
        primary = accent.text, onPrimary = onText, primaryContainer = accent.fill, onPrimaryContainer = accent.onAccent,
        inversePrimary = accent.text,
        secondary = accent.text, onSecondary = onText, secondaryContainer = accent.wash, onSecondaryContainer = Ink.primary,
        tertiary = accent.text, onTertiary = onText, tertiaryContainer = accent.wash, onTertiaryContainer = Ink.primary,
        surfaceTint = accent.surface,
        primaryFixed = accent.text, primaryFixedDim = accent.text, onPrimaryFixed = onText, onPrimaryFixedVariant = onText,
        secondaryFixed = accent.text, secondaryFixedDim = accent.text, onSecondaryFixed = onText, onSecondaryFixedVariant = onText,
        tertiaryFixed = accent.text, tertiaryFixedDim = accent.text, onTertiaryFixed = onText, onTertiaryFixedVariant = onText,
    )
}

/** Content on an accent `text` fill: black at 82 %, Segno's dark `onAccent` recipe (BP-ACC-03). */
private val OnLightAccent = Color.Black.copy(alpha = .82f)

@Composable
fun SegnoTheme(content: @Composable () -> Unit) {
    // Without a session the scheme follows the resolver's brand theme (the brand palette), not brand gold.
    val accent = remember { AccentState.of(AccentPalette.brand) }
    MaterialTheme(colorScheme = segnoColorScheme(accent), typography = SegnoTypography) {
        CompositionLocalProvider(LocalSegnoAccent provides accent, content = content)
    }
}

/** Material defaults inside [content] follow [accent], one of the resolver's accents (page or playback). */
@Composable
fun AccentTheme(accent: AccentState, content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = MaterialTheme.colorScheme.withAccent(accent), typography = MaterialTheme.typography) {
        CompositionLocalProvider(LocalSegnoAccent provides accent, content = content)
    }

/** [AccentTheme] over a cross-fading accent ([rememberAccentStateOf]): only this theme's content follows the fade (PF-13). */
@Composable
fun AccentTheme(accent: State<AccentState>, content: @Composable () -> Unit) = AccentTheme(accent.value, content)

/** The sign-in screen and the re-login sheet always wear [LoginAccent], independent of artwork (§12). */
@Composable
fun LoginTheme(content: @Composable () -> Unit) = AccentTheme(LoginAccent, content)
