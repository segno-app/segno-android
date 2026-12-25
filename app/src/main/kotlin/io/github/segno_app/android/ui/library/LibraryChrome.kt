package io.github.segno_app.android.ui.library

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.TextUnit
import io.github.segno_app.android.ui.common.CapsText
import io.github.segno_app.android.ui.common.pageHeader
import io.github.segno_app.android.ui.common.spokenText
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.android.ui.theme.Base
import kotlin.math.roundToInt
import io.github.segno_app.android.ui.theme.SegnoType
import io.github.segno_app.android.ui.theme.Ink

/** Spec §3.1 fixed colours used by the library screens. */
internal val LibOutline = Color.White.copy(alpha = .09f)

/**
 * Cap height of the font the library texts are drawn in (SegnoTheme's bundled Google Sans Flex), as a fraction of the em: its
 * "H" (default instance) is 1432 of 2000 units tall (OS/2 sCapHeight 1432, 0.716); 0.72 is what the former runtime
 * measurement (Android's glyph bounds of "H" at 100 px, rounded outward) would give, so the lift stays as it was.
 */
private const val CAP_HEIGHT_EM = .72f

/**
 * A count that shares the title's baseline is lifted by
 * (titleSize − countSize) × capHeight / 2, so its cap-height centre meets the title's. It scales with the font size, and only
 * the draw position moves (row height and every other position stay).
 */
internal fun Modifier.liftToTitleCapCentre(title: TextUnit, count: TextUnit): Modifier =
    graphicsLayer { translationY = -(title.toPx() - count.toPx()) * CAP_HEIGHT_EM / 2 }

/** "Albums", "Artists": `appbar` plus its count (tertiary, 8 dp gap), on one baseline and then centred on the title's cap height (NPS-1, PF-7). */
@Composable
internal fun LibraryTitle(title: String, count: String?, modifier: Modifier = Modifier) {
    Row(modifier.semantics(mergeDescendants = true) { heading() }, verticalAlignment = Alignment.Top) {
        Text(title, Modifier.alignByBaseline(), style = SegnoType.appbar, color = Ink.primary, maxLines = 1)
        if (count != null) Text(count, Modifier.alignByBaseline().padding(start = 8.dp)
            .liftToTitleCapCentre(SegnoType.appbar.fontSize, SegnoType.appbarCount.fontSize), style = SegnoType.appbarCount, color = Ink.tertiary, maxLines = 1)
    }
}

/**
 * Spec §0.2: label, count and hairline. A [letter] is a plain letter (`index`); any other label (months, years, play tiers)
 * is `caps`, as the Mac's `BrowserHeading`; both in `accent.text`. Label
 * and count share a baseline, the count centred on the label's cap height (NPS-1, PF-7).
 */
@Composable
internal fun SectionHeader(label: String, count: Int, letter: Boolean, accent: AccentState, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().heightIn(min = 40.dp).padding(top = 10.dp).semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically) {
        CapsHeading(label, count, accent.text, letter = letter)
        Box(Modifier.padding(start = 6.dp).weight(1f).height(1.dp).background(LibOutline))
    }
}

/**
 * A `caps` label (a plain `index` letter when [letter]) in [color], then its [count] (none when null) in quaternary
 * `small`, 8 dp after it on its baseline and centred on its cap height (NPS-1, PF-7): the library sections and the Artist
 * page's headings ("DISCOGRAPHY 7", wide-layouts §4). [spokenCount]: what TalkBack hears for the count ("7 releases"); null
 * reads the drawn number.
 */
@Composable
internal fun CapsHeading(label: String, count: Int?, color: Color, modifier: Modifier = Modifier, letter: Boolean = false,
    spokenCount: String? = null) {
    val style = if (letter) SegnoType.index else SegnoType.caps
    Row(modifier) {
        if (letter) Text(label, Modifier.alignByBaseline(), style = style, color = color, maxLines = 1)
        else CapsText(label, Modifier.alignByBaseline(), color)
        if (count != null) Text(java.text.NumberFormat.getIntegerInstance().format(count), Modifier.alignByBaseline().padding(start = 8.dp)
            .liftToTitleCapCentre(style.fontSize, SegnoType.small.fontSize)
            .then(if (spokenCount != null) Modifier.spokenText(spokenCount) else Modifier),
            style = SegnoType.small, color = Ink.quaternary, maxLines = 1)
    }
}

/**
 * BG-2: the library tabs' backdrop is Home's calm backdrop, drawn once by the shell into one [GraphicsLayer] (the same bounds
 * as the tab); [backdropBand] replays it clipped to an overlay header, so a header that returns over scrolled content is
 * opaque on exactly the pixels the page has, with no seam.
 */
internal fun Modifier.backdropBand(backdrop: GraphicsLayer?, bottom: Density.() -> Float): Modifier = drawBehind {
    val edge = bottom()
    if (edge <= 0f) return@drawBehind
    clipRect(bottom = edge) {
        drawRect(Base)
        if (backdrop != null) drawLayer(backdrop)
    }
}

/**
 * Pinned section labels never draw over content. The pinned header ([content], at [line] px from the container top,
 * moved up by [push] (given the header's measured height) when the next header arrives) sits on a band of the tab's fixed
 * backdrop from the screen top down to its own bottom (36 dp below the title bar), so rows and covers scrolling under it
 * are clipped and the band reads as part of the header. The band also takes the touches in its bounds: a tap never opens
 * a row or cover it hides, while a drag still scrolls [scroll] (through [connection], so the title bar follows).
 * Must be placed before the title bar's own band and the title bar.
 */
@Composable
internal fun PinnedHeaderBand(backdrop: GraphicsLayer?, scroll: ScrollableState, connection: NestedScrollConnection, line: () -> Float,
    push: Density.(extent: Float) -> Float, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    var height by remember { mutableIntStateOf(0) }
    val extent: Density.() -> Float = { if (height > 0) height.toFloat() else 40.dp.toPx() }
    val bottom: Density.() -> Float = { line() + push(extent()) + extent() }
    Box(Modifier.fillMaxSize().backdropBand(backdrop, bottom)) {
        Box(Modifier.fillMaxWidth()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, bottom().roundToInt().coerceAtLeast(0)))
                layout(placeable.width, placeable.height) { placeable.place(0, 0) }
            }
            .nestedScroll(connection).scrollable(scroll, Orientation.Vertical, reverseDirection = true))
        Box(Modifier.offset { IntOffset(0, line().roundToInt()) }.graphicsLayer { translationY = push(extent()) }
            .onSizeChanged { height = it.height }.then(modifier).testTag("pinnedSection")) { content() }
    }
}

/**
 * Enter-always app bar (spec §1/§2): moves with the content's actual scroll, so it scrolls away with the list and
 * returns on any upward scroll, and never moves when the list cannot scroll.
 */
@Stable
internal class EnterAlwaysHeader {
    var heightPx by mutableFloatStateOf(0f)
    var offsetPx by mutableFloatStateOf(0f)
    val connection = object : NestedScrollConnection {
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            offsetPx = (offsetPx + consumed.y).coerceIn(-heightPx, 0f)
            return Offset.Zero
        }
    }
    fun hide() { offsetPx = -heightPx }
    fun show() { offsetPx = 0f }
    /** Draw offset of a bar that sits below a [statusPx] inset: hidden means fully off-screen, inset included. */
    fun drawOffset(statusPx: Float): Float = if (heightPx <= 0f) 0f else offsetPx * (heightPx + statusPx) / heightPx
    /** Bottom edge of the bar in px below the status bar. */
    val bottomPx: Float get() = heightPx + offsetPx
}

/** A tab's [EnterAlwaysHeader]: at the very top of [list] the title always shows (also after a programmatic scroll or jump to the start). */
@Composable
internal fun rememberEnterAlwaysHeader(list: ScrollableState): EnterAlwaysHeader {
    val header = remember { EnterAlwaysHeader() }
    LaunchedEffect(list, header) { snapshotFlow { list.canScrollBackward }.collect { if (!it) header.show() } }
    return header
}

/**
 * The library tab's title bar ([content], below the status bar's [statusPx]) as an [EnterAlwaysHeader]: it moves with
 * [list]'s scroll and returns over scrolled rows on the backdrop's own pixels ([backdropBand]). Place it after the list
 * and the pinned section band.
 */
@Composable
internal fun EnterAlwaysHeaderBar(header: EnterAlwaysHeader, backdrop: GraphicsLayer?, list: ScrollableState, statusPx: Float,
    content: @Composable ColumnScope.() -> Unit) {
    if (backdrop != null) Box(Modifier.fillMaxSize().backdropBand(backdrop) {
        if (header.offsetPx <= -header.heightPx || !list.canScrollBackward) 0f else statusPx + header.bottomPx
    })
    Column(Modifier.offset { IntOffset(0, header.drawOffset(statusPx).roundToInt()) }.statusBarsPadding().fillMaxWidth()
        .onSizeChanged { header.heightPx = it.height.toFloat() }.pageHeader(), content = content)
}

/**
 * Chip change (spec §0.5): the list crossfades in 150 ms from the top, [header] shown. Runs once [sort] (the sort the
 * list shows) changes; [scrollToTop] jumps the list. The returned alpha goes on the list's graphics layer.
 */
@Composable
internal fun rememberSortFade(sort: Any, header: EnterAlwaysHeader, scrollToTop: suspend () -> Unit): Animatable<Float, AnimationVector1D> {
    val fade = remember { Animatable(1f) }
    var shownSort by remember { mutableStateOf(sort) }
    LaunchedEffect(sort) {
        if (shownSort != sort) { shownSort = sort; fade.snapTo(0f); scrollToTop(); header.show(); fade.animateTo(1f, tween(150)) }
    }
    return fade
}

/** A visible lazy item in container coordinates (0 = the list's top edge, including the content padding). */
internal class VisibleItem(val index: Int, val top: Int, val size: Int, val key: Any?)

internal fun LazyListState.visibleItems(): List<VisibleItem> = layoutInfo.let { info ->
    info.visibleItemsInfo.map { VisibleItem(it.index, it.offset - info.viewportStartOffset, it.size, it.key) }
}

internal fun LazyGridState.visibleItems(): List<VisibleItem> = layoutInfo.let { info ->
    info.visibleItemsInfo.map { VisibleItem(it.index, it.offset.y - info.viewportStartOffset, it.size.height, it.key) }
}

/**
 * Spec §0.3: the section pinned at [line] (px from the container top). [headers] holds each section header's lazy item
 * index, ascending. -1 until the first header has scrolled under the line.
 */
internal fun pinnedSection(headers: IntArray, items: List<VisibleItem>, line: Float): Int {
    if (headers.isEmpty() || items.isEmpty()) return -1
    val probe = items.firstOrNull { it.top + it.size > line } ?: items.last()
    var low = 0; var high = headers.size - 1; var found = -1
    while (low <= high) {
        val mid = (low + high) / 2
        if (headers[mid] <= probe.index) { found = mid; low = mid + 1 } else high = mid - 1
    }
    // The probe can be the header itself while it is still below the line (the list's top): not pinned yet.
    if (found >= 0 && items.firstOrNull { it.index == headers[found] }?.let { it.top > line } == true) found--
    return found
}

/** Push-up (spec §0.3): when the next header is less than [extent] below the line, the pinned one moves up with it. */
internal fun pinnedPush(headers: IntArray, items: List<VisibleItem>, section: Int, line: Float, extent: Float): Float {
    val next = headers.getOrNull(section + 1) ?: return 0f
    val item = items.firstOrNull { it.index == next } ?: return 0f
    return (item.top - line - extent).coerceAtMost(0f)
}
