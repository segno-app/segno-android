package io.github.segno_app.android.ui.theme

import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Typography
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import io.github.segno_app.android.R

/** Design language §2: the four text levels on pages, sheets and menus. Opaque values only where alpha would stack. */
object Ink {
    val primary = Color(0xFFF1F1EE)
    val secondary = primary.copy(alpha = .66f)
    val tertiary = primary.copy(alpha = .44f)
    val quaternary = primary.copy(alpha = .28f)
    /** [secondary] composited on the window, for glass and Material's `onSurfaceVariant`. */
    val secondaryOpaque = Color(0xFFA0A09D)
}

/** Status colours (design language §2), not ink. */
val Danger = Color(0xFFE5675E)
val Caution = Color(0xFFF2C46B)

@OptIn(ExperimentalTextApi::class)
private fun flex(weight: Int, opticalSize: Float? = null) = Font(R.font.google_sans_flex, FontWeight(weight),
    variationSettings = FontVariation.Settings(*listOfNotNull(FontVariation.weight(weight),
        opticalSize?.let { FontVariation.opticalSizing(it.sp) }).toTypedArray()))

/** Google Sans Flex at its six registered weights (design language §1); nothing else is registered. */
val SegnoFontFamily = FontFamily(listOf(400, 500, 600, 650, 700, 800).map { flex(it) })

private fun role(weight: Int, size: Float, line: Float, tracking: Float = 0f, tnum: Boolean = false,
    family: FontFamily = SegnoFontFamily) = TextStyle(fontFamily = family, fontWeight = FontWeight(weight),
    fontSize = size.sp, lineHeight = line.sp, letterSpacing = tracking.em).let { if (tnum) it.tabular() else it }

/** [this] with tabular figures, for a role whose numbers change while you watch them (design language §1). */
fun TextStyle.tabular() = copy(fontFeatureSettings = "tnum")

/**
 * Design language §1: a `display*` title's fit to one line, from its role's size down to [min] (20; the Artist name 22) in
 * 1 sp steps; below that it truncates. For `Text(autoSize = …)` with `maxLines = 1`.
 */
fun TextStyle.oneLineSteps(min: TextUnit = 20.sp) = TextAutoSize.StepBased(min, fontSize, 1.sp)

/** A big title's 800 instance with `opsz` at its size (design language §1, optical size). */
private fun display(size: Float, line: Float) = role(800, size, line, -.02f, family = FontFamily(flex(800, size)))

/**
 * Design language §1: one role, one style. A role with a fit-to-width step gives its largest size. `caps` is drawn
 * uppercase by [io.github.segno_app.android.ui.common.CapsText] (a style cannot uppercase); counts after `caps` / `index` use [small].
 */
object SegnoType {
    val display = display(26f, 30f)
    val displayArtist = display(32f, 36f)
    /** Wide-layouts §8: detail-page titles on tablets only; phone landscape keeps [display] / [displayArtist]. */
    val displayWide = display(40f, 44f)
    val displayWideArtist = display(48f, 52f)
    val title = display(27f, 31f)
    val appbar = role(650, 22f, 28f, -.01f)
    /** The count beside an [appbar] title ("Albums 412"). */
    val appbarCount = role(500, 13f, 17f, tnum = true)
    val bar = role(700, 18f, 24f)
    val title2 = role(700, 16f, 21f)
    /** [title2] on tablets (wide-layouts §8). */
    val title2Wide = role(700, 18f, 24f)
    val title2Quiet = role(400, 16f, 21f)
    /** [title2Quiet] beside [title2Wide] on tablets (design language: 18 / 24 with `title2`). */
    val title2QuietWide = role(400, 18f, 24f)
    /** The split stage's Up Next header: the album's or playlist's name, up to two lines. */
    val runTitle = role(600, 24f, 29f)
    val item = role(500, 16f, 21f)
    val row = role(400, 15f, 20f)
    val body = role(400, 14f, 18f)
    val bodyStrong = role(600, 14f, 18f)
    val detail = role(400, 12.5f, 16f)
    val detailHeader = role(400, 13f, 17f)
    val small = role(400, 12f, 16f, tnum = true)
    val label = role(600, 13.5f, 18f)
    val caps = role(650, 12f, 16f, .1f)
    val index = role(700, 15f, 20f, tnum = true)
    val capsLetter = role(700, 20f, 24f)
    val year = role(800, 15f, 20f, -.01f, tnum = true)
    val bubbleLetter = role(800, 30f, 36f)
    val bubbleLabel = role(700, 15f, 20f)
}

/** Material's 15 slots filled from the roles (design language §1), so a component default lands on a role. */
internal val SegnoTypography = Typography(
    displayLarge = SegnoType.display, displayMedium = SegnoType.display, displaySmall = SegnoType.display,
    headlineLarge = SegnoType.appbar, headlineMedium = SegnoType.appbar, headlineSmall = SegnoType.appbar,
    titleLarge = SegnoType.appbar, titleMedium = SegnoType.item, titleSmall = SegnoType.bodyStrong,
    bodyLarge = SegnoType.row, bodyMedium = SegnoType.body, bodySmall = SegnoType.detail,
    labelLarge = SegnoType.label, labelMedium = SegnoType.label, labelSmall = SegnoType.caps)
