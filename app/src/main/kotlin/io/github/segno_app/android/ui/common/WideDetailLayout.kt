package io.github.segno_app.android.ui.common

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.ui.theme.SegnoType

/** The text inset the detail pages' lists keep inside their column (title blocks, rows, headings), as in phone portrait. */
internal val TextInset = 20.dp

/** Back's and ⋮'s 48 dp boxes start 12 dp outside the content edge, so their 24 dp glyphs sit on it (mock `topRow`). */
internal val TopRowInset = 12.dp

/** The top row (Back, ⋮, the pinned bar's row): 48 dp under the status bar, 24–72 on a phone (wide-layouts §3). */
internal val WideTopRow = 48.dp

internal val WindowShape.isTablet get() = this == WindowShape.TabletLandscape || this == WindowShape.TabletPortrait

/**
 * wide-layouts §1 and §3–§5: the geometry of a wide album, playlist or artist page. On phone landscape and tablet landscape
 * ([beside]) the framed art stays at the start and only the end column scrolls; on tablet portrait the art heads the page,
 * the title block bottom-aligned beside it, and the list runs full width below. All edges are from the window's edges.
 */
@Immutable
internal data class WideDetail(
    val shape: WindowShape,
    /** The framed art's edge. */
    val art: Dp,
    /** Art and content top: the top row, plus 16 on tablets (72 on a phone, 88 on a tablet with a 24 dp status bar). */
    val top: Dp,
    /** The art's start edge: safe inset plus margin. */
    val start: Dp,
    /** The content's end edge: safe inset plus margin. */
    val end: Dp,
    /** Art to text. */
    val gap: Dp,
) {
    val beside: Boolean get() = shape != WindowShape.TabletPortrait
    /** Beside: where the scrolling end column starts, [TextInset] before the text edge (the lists keep their own inset). */
    val columnStart: Dp get() = if (beside) start + art + gap - TextInset else 0.dp
    /** The list's content padding inside the column. */
    val listStart: Dp get() = if (beside) 0.dp else start - TextInset
    val listEnd: Dp get() = end - TextInset
    /** The pinned bar's row keeps clear of Back (stacked; beside, Back sits over the art column) and of ⋮ (both stay above it). */
    val barStart: Dp get() = if (beside) TextInset else start - TopRowInset + 48.dp + 8.dp
    val barEnd: Dp get() = end - TopRowInset + 48.dp + 8.dp
}

/**
 * wide-layouts §1: margins PL 24 (beside the rail the start is [RailContentGap]: `pageSafeSides().start` counts the rail's 80,
 * wide-layouts §7, so the art starts 16 after the rail; without it, the dock fallback, the start is 24 too), tablets
 * [TabletMargin]; art to text 32 (PL, TP), 48 (TL); largest art
 * 300 (PL), 380 (TL), 320 (TP). Beside the list (PL, TL) the art is at most safe bottom − top − 16, so a taller nav bar or a
 * short split-screen window shrinks it instead of clipping it ([top] is the status bar plus the 48 dp top row, counted once).
 * Never more than half the width left after the margins and the gap: a split-screen tablet window (640 wide, tablet
 * portrait) keeps room for the title block beside the art. Null in phone portrait (today's page).
 */
internal fun wideDetail(shape: WindowShape, width: Dp, statusTop: Dp, safeBottom: Dp, safeStart: Dp, safeEnd: Dp, rail: Boolean): WideDetail? {
    val (largest, gap) = when (shape) {
        WindowShape.PhonePortrait -> return null
        WindowShape.PhoneLandscape -> 300.dp to 32.dp
        WindowShape.TabletLandscape -> 380.dp to 48.dp
        WindowShape.TabletPortrait -> 320.dp to 32.dp
    }
    val margin = shapeMargin(shape)
    val top = statusTop + WideTopRow + if (shape.isTablet) 16.dp else 0.dp
    val start = safeStart + if (rail && shape == WindowShape.PhoneLandscape) RailContentGap else margin
    val end = safeEnd + margin
    val fitsHeight = if (shape == WindowShape.TabletPortrait) largest else safeBottom - top - 16.dp
    val fitsWidth = (width - start - end - gap) / 2
    return WideDetail(shape, minOf(largest, fitsHeight, fitsWidth).coerceAtLeast(0.dp), top, start, end, gap)
}

/**
 * What the wide geometries (this page's and Now Playing's) count of a window [height] tall: the status bar, the safe bottom
 * (the window less the system bars and a cutout at the bottom) and the [pageSafeSides].
 */
@Immutable
internal data class WideInsets(val statusTop: Dp, val safeBottom: Dp, val start: Dp, val end: Dp)

@Composable
internal fun wideInsets(height: Dp): WideInsets {
    val safe = pageSafeSides()
    return WideInsets(statusBarTop(), height - systemBottom(), safe.start, safe.end)
}

/** The [WideDetail] of this window; null in phone portrait. */
@Composable
internal fun wideDetail(): WideDetail? {
    val size = LocalWindowInfo.current.containerDpSize
    val shape = windowShape(size.width, size.height)
    if (shape == WindowShape.PhonePortrait) return null
    val insets = wideInsets(size.height)
    return wideDetail(shape, size.width, insets.statusTop, insets.safeBottom, insets.start, insets.end, LocalRail.current)
}

/** wide-layouts §3/§5/§8: a detail page's title: `display.wide` on tablets, `display` elsewhere (phone portrait included). */
internal fun detailTitleRole(shape: WindowShape?): TextStyle = if (shape?.isTablet == true) SegnoType.displayWide else SegnoType.display

/** wide-layouts §3/§8: the artist link under a title: `title2` at 18 / 24 on tablets. */
internal fun detailLinkRole(shape: WindowShape?): TextStyle = if (shape?.isTablet == true) SegnoType.title2Wide else SegnoType.title2

/** wide-layouts §4: the artist name: `display.wide` 48 / 52 on tablets, `display.artist` 32 elsewhere; both step down to 22. */
internal fun artistNameRole(shape: WindowShape?): TextStyle = if (shape?.isTablet == true) SegnoType.displayWideArtist else SegnoType.displayArtist

/** wide-layouts §4: Timeline covers: 88 on phone landscape, 112 elsewhere. */
internal fun timelineCover(shape: WindowShape?): Dp = if (shape == WindowShape.PhoneLandscape) 88.dp else 112.dp

/**
 * The wide detail pages' one frame (wide-layouts §3–§5). Beside ([WideDetail.beside]): [art] fixed at the start, and [column] (the
 * page's list and its pinned bar) in the end column, which alone scrolls. Stacked (tablet portrait): [column] full width, the
 * art in the list's header ([WideDetailHeader]). Back and ⋮ stay on the top row above everything, over the page dye, on a
 * dark circle while [list] scrolls under them ([wideGlass]; stacked only). A page whose list starts below the top row
 * passes no [list].
 */
@Composable
internal fun WideDetailLayout(wide: WideDetail, back: () -> Unit, menu: () -> Unit, menuLabel: String, menuTag: String,
    menuEnabled: Boolean = true, list: LazyListState? = null, barShown: Boolean = false, art: @Composable (Modifier) -> Unit,
    column: @Composable BoxScope.() -> Unit) {
    val glass = if (list == null) 0f else wideGlass(wide, list, barShown)
    Box(Modifier.fillMaxSize()) {
        if (wide.beside) {
            art(Modifier.padding(start = wide.start, top = wide.top).size(wide.art))
            Box(Modifier.fillMaxSize().padding(start = wide.columnStart), content = column)
        } else Box(Modifier.fillMaxSize(), content = column)
        val fill = Color.Black.copy(alpha = if (wide.beside) 0f else .36f * glass)
        // A11Y-1 P1: Back and the menu are read before the list they are drawn over.
        GlassIconButton(menu, Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(end = wide.end - TopRowInset)
            .pageHeader().testTag(menuTag), fill, enabled = menuEnabled) { Icon(Icons.Default.MoreVert, menuLabel) }
        GlassIconButton(back, Modifier.statusBarsPadding().padding(start = wide.start - TopRowInset).pageHeader(), fill) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
        }
    }
}

/**
 * wide-layouts §3/§4: the glass behind Back and ⋮ on tablet portrait, where the art scrolls under the top row: none at rest, faded in
 * while [list] is scrolled, faded out with the bar's 150 ms when [barShown]. Beside the list nothing scrolls under them.
 */
@Composable
private fun wideGlass(wide: WideDetail, list: LazyListState, barShown: Boolean): Float {
    val under by remember(list) { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 } }
    return collapsedBarAlpha(!wide.beside && under && !barShown, "Top row glass")
}

/**
 * A wide page's header item: beside, the title [block] alone (the art is fixed at the start); stacked (tablet portrait), the
 * art at the start with the block bottom-aligned beside it. The block keeps its own [TextInset] start padding.
 */
@Composable
internal fun WideDetailHeader(wide: WideDetail, art: @Composable (Modifier) -> Unit, modifier: Modifier = Modifier, block: @Composable () -> Unit) {
    if (wide.beside) Box(modifier.fillMaxWidth()) { block() }
    else Row(modifier.fillMaxWidth().padding(start = TextInset), verticalAlignment = Alignment.Bottom) {
        art(Modifier.size(wide.art))
        Box(Modifier.weight(1f).padding(start = wide.gap - TextInset)) { block() }
    }
}
