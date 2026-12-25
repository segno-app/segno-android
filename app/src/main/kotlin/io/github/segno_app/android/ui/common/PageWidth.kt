package io.github.segno_app.android.ui.common

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// Wide layouts (docs/wide-layouts.md): one set of width rules for every page.
// Plain dp thresholds, not WindowSizeClass: the spec's own numbers (600, 720, 480), M3 adaptive is not a
// dependency, and pure Dp functions are unit-tested without a window.

/** A page under 600 dp keeps today's 16 margin; a wider one takes M3's 24 (medium and expanded). */
fun pageMargin(width: Dp): Dp = if (width < 600.dp) 16.dp else 24.dp

/** Pages and lists never stretch: their content is a centred column of at most this; the backdrop or dye runs to the edges. */
val PageColumnMax = 720.dp

/** The side gutter that centres a [PageColumnMax] column in a page [width] wide; 0 on a phone in portrait. */
fun pageColumnInset(width: Dp): Dp = ((width - PageColumnMax) / 2).coerceAtLeast(0.dp)

/** Start and end padding of a page's content. */
@Immutable
data class PageSides(val start: Dp, val end: Dp) {
    /** Both sides plus [margin]. */
    operator fun plus(margin: Dp) = PageSides(start + margin, end + margin)
    /** Each side plus the [other]'s. */
    operator fun plus(other: PageSides) = PageSides(start + other.start, end + other.end)
}

/**
 * The system's side insets (a cutout or a 3-button bar at the side in landscape); none on a phone in portrait. Not the
 * keyboard: it never insets the sides, and reading it would recompose the page on every frame it moves.
 */
@Composable
fun systemSafeSides(): PageSides {
    val direction = LocalLayoutDirection.current
    val safe = WindowInsets.systemBars.union(WindowInsets.displayCutout).asPaddingValues()
    return PageSides(safe.calculateStartPadding(direction), safe.calculateEndPadding(direction))
}

/** The status bar's height (0 where there is none). */
@Composable
internal fun statusBarTop(): Dp = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()

/** The navigation bar's height at the bottom (0 with gesture navigation hidden, or a side bar in landscape). */
@Composable
internal fun navBarBottom(): Dp = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

/** What the system bars and a cutout take at the window's bottom: a [height] tall window's safe bottom is `height − this`. */
@Composable
internal fun systemBottom(): Dp = WindowInsets.systemBars.union(WindowInsets.displayCutout).asPaddingValues().calculateBottomPadding()

/** True where the library's pages sit beside the rail (phone landscape, wide-layouts §7); the shell provides it, Now Playing never sees it. */
val LocalRail = compositionLocalOf { false }

/** The rail's room at the start: 8 + its 64 + 8 (wide-layouts §7). */
val RailClearance = 80.dp

/**
 * Beside the rail a page's content starts this far after [RailClearance]: 16 after the rail itself, 88 from the edge
 * (wide-layouts §1). The clearance already holds the rail's own 8, so a page margin on top would be 104.
 */
val RailContentGap = 8.dp

/** Tablets' page margin (wide-layouts §1): Home and the detail pages; the Albums and Artists grids keep [pageMargin] (wide-layouts §6). */
val TabletMargin = 40.dp

/** Wide-layouts §1: Home's and the detail pages' margin by window shape: 16 on a phone in portrait, 24 in landscape, [TabletMargin] on tablets. */
fun shapeMargin(shape: WindowShape): Dp = when {
    shape.isTablet -> TabletMargin
    shape == WindowShape.PhoneLandscape -> 24.dp
    else -> 16.dp
}

/**
 * A page's own margins inside the [pageSafeSides]: [margin] at both sides, but beside the [rail] only [RailContentGap]
 * at the start. Without the rail (the dock fallback on a short window) the start is [margin] like the end.
 */
fun pageMargins(margin: Dp, rail: Boolean): PageSides = PageSides(if (rail) RailContentGap else margin, margin)

/** [system] with the rail counted at the start: the one place it is (wide-layouts §7), so nothing adds it twice. */
fun pageSides(system: PageSides, rail: Boolean): PageSides = if (rail) system.copy(start = system.start + RailClearance) else system

/** The side insets a page's content keeps clear of: the [systemSafeSides], plus the rail at the start beside it. */
@Composable
fun pageSafeSides(): PageSides = pageSides(systemSafeSides(), LocalRail.current)

/**
 * Content padding that puts a page or list of a page [width] wide in the centred [PageColumnMax] column, clear of the
 * [pageSafeSides]. Pages pad their lists with it rather than narrowing the page, so the dye runs to the edges and a drag
 * beside the column still scrolls.
 */
@Composable
fun pageColumnSides(width: Dp): PageSides {
    val safe = pageSafeSides()
    val column = pageColumnInset(width)
    return PageSides(maxOf(column, safe.start), maxOf(column, safe.end))
}

/**
 * The four window shapes (docs/wide-layouts.md). Under 600 dp wide (split screen included) is phone portrait's layout; from
 * 600, under 480 dp tall is phone landscape, else a tablet, landscape when wider than tall or near square
 * ([NearSquareRatio]), so a foldable's inner screen keeps one layout whichever way it is held.
 */
enum class WindowShape { PhonePortrait, PhoneLandscape, TabletPortrait, TabletLandscape }

/**
 * A tablet window whose long side is at most this times its short side is near square and always tablet
 * landscape (the side-by-side layout), even a little taller than wide; rotating it only turns the picture. The Pixel
 * Fold's inner screen (about 851 × 883 dp, 1.04) is one; a real tablet in portrait (800 × 1280, 1.6) is not.
 */
const val NearSquareRatio = 1.15f

fun windowShape(width: Dp, height: Dp): WindowShape = when {
    width < 600.dp -> WindowShape.PhonePortrait
    height < 480.dp -> WindowShape.PhoneLandscape
    width > height || height / width <= NearSquareRatio -> WindowShape.TabletLandscape
    else -> WindowShape.TabletPortrait
}

/** The [WindowShape] of the window this composition is in. */
@Composable
fun windowShape(): WindowShape = LocalWindowInfo.current.containerDpSize.let { windowShape(it.width, it.height) }
