package io.github.segno_app.android.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.ui.common.TextInset
import io.github.segno_app.android.ui.common.TopRowInset
import io.github.segno_app.android.ui.common.WindowShape
import io.github.segno_app.android.ui.common.wideInsets
import io.github.segno_app.android.ui.common.windowShape

/**
 * Wide-layouts §1 and §6: Now Playing on a wide window, the cover framed (phone portrait keeps today's full-bleed sleeve:
 * no [WideNowPlaying]). Edges are from the window's top and start edges; column boxes reach [TextInset] past their text,
 * because the controls keep their own 20 dp insets.
 * - Phone landscape: the cover (at most 320) centred in the safe band, clear of the collapse button, the controls column
 *   beside it from the cover's top, with the Up next row under the transport.
 * - Tablet landscape: the split stage. The cover (at most 440) with the controls under it, the playing run beside it as
 *   tall as the stage; centred in the window. Under [SplitRoomMin] of room (a near-square window from 600 dp) it stacks
 *   as tablet portrait.
 * - Tablet portrait: the cover (at most 480) above phone portrait's controls, the stage centred in the window.
 */
@Immutable
internal data class WideNowPlaying(
    val shape: WindowShape,
    /** The framed cover's edge and its top-start corner. */
    val cover: Dp,
    val coverStart: Dp,
    val coverTop: Dp,
    /** The controls column's box. */
    val columnStart: Dp,
    val columnTop: Dp,
    val columnWidth: Dp,
    val columnHeight: Dp,
    /** Tablet landscape: the Up Next run's box beside the stage; null elsewhere (the Up next row under the transport). */
    val run: Area?,
) {
    @Immutable
    data class Area(val start: Dp, val top: Dp, val width: Dp, val height: Dp)

    /** Landscape (phone and tablet): the 72 dp play squircle and a tighter transport; tablet portrait keeps portrait's. */
    val compact: Boolean get() = shape != WindowShape.TabletPortrait
    /** Phone landscape: the column starts beside the top row, so its title keeps clear of the collapse and queue buttons. */
    val besideTopRow: Boolean get() = shape == WindowShape.PhoneLandscape
    val columnBottom: Dp get() = columnTop + columnHeight
}

/**
 * On the split stage the Up Next header names an album [run] (its release, year
 * and stars), so the line under the cover is the artist alone; elsewhere, and for single songs, "Artist · Album" stays.
 */
internal fun WideNowPlaying?.creditIsArtistOnly(run: UpNextRun?): Boolean = this?.run != null && run?.loose == false

/** Largest covers (wide-layouts §1): Now Playing 320 (phone landscape), 440 (tablet landscape), 480 (tablet portrait). */
private val PhoneLandscapeCover = 320.dp
private val TabletLandscapeCover = 440.dp
private val TabletPortraitCover = 480.dp
/** The top row's collapse and queue buttons (48, [TopRowInset] in from the safe edge) plus 8: the cover stays beside them. */
internal val TopRowClear = TopRowInset + 48.dp + 8.dp
/** The safe band's inset from the status bar and the safe bottom. */
private val BandInset = 16.dp
/** Phone landscape (wide-layouts §1): art to text 32, end margin 24. */
private val BesideGap = 32.dp
private val BesideEnd = 24.dp
/** The controls' narrowest text: with the 20 dp insets, room for the transport (304 compact, 316 with the 84 dp button). */
private val ColumnTextMin = 300.dp
/** Tablet landscape: between the stage's halves, and the cover to its controls. */
private val SplitGap = 72.dp
private val SplitControlsGap = 16.dp
/** Tablet landscape's split needs two halves of [ColumnTextMin] text (plus their insets) [SplitGap] apart: 712. */
private val SplitRoomMin = (ColumnTextMin + TextInset) * 2 + SplitGap
/** Tablet portrait: the cover to the controls, as phone portrait's sleeve + 12. */
private val StackedControlsGap = 12.dp

/**
 * Hand-measured (no Compose way to ask a column's height before the cover beside it is sized): the controls at font scale 1.
 * Compact: title 31, artist line 27, stars and chip 48, waveform 48, times 16, transport 72 + 16 (no Up next row). Portrait:
 * the same with the 84 + 32 transport, the Up next row (84) and some air. A larger font scrolls the column instead.
 */
internal val CompactControls = 260.dp
internal val PortraitControls = 380.dp

/**
 * The wide Now Playing of a [shape] window [width] wide, with [statusTop] at the top, [safeBottom] the safe area's bottom
 * edge and [safeStart] / [safeEnd] its sides; null in phone portrait.
 */
internal fun wideNowPlaying(shape: WindowShape, width: Dp, statusTop: Dp, safeBottom: Dp, safeStart: Dp, safeEnd: Dp): WideNowPlaying? {
    val bandTop = statusTop + BandInset
    val band = (safeBottom - BandInset - bandTop).coerceAtLeast(0.dp)
    val room = (width - safeStart - safeEnd).coerceAtLeast(0.dp)
    /** Between the top row's buttons: a tablet's cover stays clear of both. */
    val inner = (room - TopRowClear * 2).coerceAtLeast(0.dp)
    /** A tablet's controls under a [cover]: as wide as it, never narrower than [ColumnTextMin] (the cover centred above), at most [most]. */
    fun text(cover: Dp, most: Dp) = maxOf(cover, ColumnTextMin).coerceAtMost(most.coerceAtLeast(0.dp))
    // A tablet landscape window too narrow for the split's two columns stacks instead, so the transport keeps its width.
    val layout = if (shape == WindowShape.TabletLandscape && room < SplitRoomMin) WindowShape.TabletPortrait else shape
    return when (layout) {
        WindowShape.PhonePortrait -> null
        WindowShape.PhoneLandscape -> {
            val coverStart = safeStart + BesideEnd
            val textEnd = width - safeEnd - BesideEnd
            val cover = minOf(PhoneLandscapeCover, band, textEnd - ColumnTextMin - BesideGap - coverStart).coerceAtLeast(0.dp)
            val top = bandTop + (band - cover) / 2
            val textStart = coverStart + cover + BesideGap
            WideNowPlaying(layout, cover, coverStart, top, textStart - TextInset, top, textEnd - textStart + TextInset * 2,
                (safeBottom - top).coerceAtLeast(0.dp), run = null)
        }
        WindowShape.TabletLandscape -> {
            val cover = minOf(TabletLandscapeCover, band - SplitControlsGap - CompactControls, (inner - SplitGap) / 2).coerceAtLeast(0.dp)
            val stage = cover + SplitControlsGap + CompactControls
            // Two halves SplitGap apart, centred: the cover and its controls, and the run.
            val half = text(cover, (room - SplitGap) / 2 - TextInset)
            val stageStart = safeStart + (room - half * 2 - SplitGap) / 2
            val top = bandTop + ((band - stage) / 2).coerceAtLeast(0.dp)
            val columnTop = top + cover + SplitControlsGap
            WideNowPlaying(layout, cover, stageStart + (half - cover) / 2, top, stageStart - TextInset, columnTop, half + TextInset * 2,
                (safeBottom - columnTop).coerceAtLeast(0.dp),
                run = WideNowPlaying.Area(stageStart + half + SplitGap - TextInset, top, half + TextInset * 2, stage))
        }
        WindowShape.TabletPortrait -> {
            // The controls get as much height as the cover is wide (phone portrait's proportions), at least their own.
            fun stage(cover: Dp) = cover + StackedControlsGap + maxOf(cover, PortraitControls)
            val fit = minOf(TabletPortraitCover, inner)
            val cover = when {
                stage(fit) <= band -> fit
                (band - StackedControlsGap) / 2 >= PortraitControls -> (band - StackedControlsGap) / 2
                else -> band - StackedControlsGap - PortraitControls
            }.coerceIn(0.dp, fit)
            val text = text(cover, room - TextInset * 2)
            val top = bandTop + ((band - stage(cover)) / 2).coerceAtLeast(0.dp)
            WideNowPlaying(layout, cover, safeStart + (room - cover) / 2, top, safeStart + (room - text) / 2 - TextInset,
                top + cover + StackedControlsGap, text + TextInset * 2, maxOf(cover, PortraitControls), run = null)
        }
    }
}

/** The [WideNowPlaying] of a window [width] × [height] (Now Playing's own box); null in phone portrait. */
@Composable
internal fun wideNowPlaying(width: Dp, height: Dp): WideNowPlaying? {
    val shape = windowShape(width, height)
    if (shape == WindowShape.PhonePortrait) return null
    val insets = wideInsets(height)
    return wideNowPlaying(shape, width, insets.statusTop, insets.safeBottom, insets.start, insets.end)
}

/**
 * One frame of the framed cover's open or close: the cover's layer (origin top-left, laid out at [to]) drawn at the rect
 * between [from] and [to] at progress [p], its corners between [fromRadius] and [toRadius]. [radius] is in the layer's own
 * px (before its scale), so the visible corner is the lerped one. All rects and radii in root px.
 */
internal data class CoverMorph(val scale: Float, val translationX: Float, val translationY: Float, val radius: Float)

internal fun coverMorph(from: Rect, fromRadius: Float, to: Rect, toRadius: Float, p: Float): CoverMorph {
    // A window too small for any cover lays out a 0 dp one: nothing to scale or round.
    if (to.width <= 0f) return CoverMorph(1f, 0f, 0f, 0f)
    val scale = (from.width + (to.width - from.width) * p) / to.width
    val radius = if (scale > 0f) (fromRadius + (toRadius - fromRadius) * p) / scale else 0f
    return CoverMorph(scale, (from.left - to.left) * (1 - p), (from.top - to.top) * (1 - p), radius)
}

/**
 * One frame of phone portrait's open or close: the full-bleed sleeve's layer (origin top-left, laid out at 0, 0, [width] ×
 * [height], no corner) drawn at the rect between [from] and its own at progress [p]. The scale is per axis (the sleeve may
 * be a crop); the corner [radiusX] × [radiusY] is in the layer's own px, so the visible one shrinks from [fromRadius] to none.
 */
internal data class SleeveMorph(val scaleX: Float, val scaleY: Float, val translationX: Float, val translationY: Float,
    val radiusX: Float, val radiusY: Float)

internal fun sleeveMorph(from: Rect, fromRadius: Float, width: Float, height: Float, p: Float): SleeveMorph {
    // A transient 0 px measure: nothing to scale or round.
    if (width <= 0f || height <= 0f) return SleeveMorph(1f, 1f, 0f, 0f, 0f, 0f)
    val scaleX = (from.width + (width - from.width) * p) / width
    val scaleY = (from.height + (height - from.height) * p) / height
    val corner = fromRadius * (1 - p)
    return SleeveMorph(scaleX, scaleY, from.left * (1 - p), from.top * (1 - p),
        if (scaleX > 0f) corner / scaleX else 0f, if (scaleY > 0f) corner / scaleY else 0f)
}

/**
 * The mini player's cover in root px (MiniPlayer: [edge] wide, [inset] in from the row's start edge and from its top): a
 * wide open starts there. [span] is the row's left and right edge, [top] its top; in RTL the cover sits at the right.
 */
internal fun miniCoverRect(span: ClosedFloatingPointRange<Float>, top: Float, rtl: Boolean, inset: Float, edge: Float): Rect {
    val left = if (rtl) span.endInclusive - inset - edge else span.start + inset
    return Rect(left, top + inset, left + edge, top + inset + edge)
}
