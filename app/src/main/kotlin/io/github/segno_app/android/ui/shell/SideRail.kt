package io.github.segno_app.android.ui.shell

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import io.github.segno_app.android.ui.theme.AccentState
import io.github.segno_app.android.ui.theme.Ink

/** The rail's width, and how far it slides out to the start as Now Playing opens. */
private val RailWidth = 64.dp
private val RailSlide = 72.dp
private val RailFull = 356.dp
private val RailNoPause = 304.dp

/**
 * Wide-layouts §7, the rail on phone landscape, in dp from the window's top and start edges: a 64 dp capsule 8 dp past the
 * system start inset, centred in the safe band (status bar to the bottom inset). Under a 372 dp band (356 + 8 each side)
 * its pause button drops out and it is 304 tall; under 304 there is no rail ([railGeometry] is null).
 */
@Immutable
internal data class RailGeometry(val statusTop: Dp, val safeBottom: Dp, val start: Dp, val height: Dp, val pause: Boolean) {
    /**
     * The cover's rect in root px, mirrored in RTL: where Now Playing opens from and closes onto. Computed as [SideRail] and
     * [io.github.segno_app.android.ui.player.RailPlayer] lay it out: every fixed size and padding rounded to whole px on its own
     * (`roundToPx`), centring rounded as `BiasAlignment` does, so it lands on the laid-out cover at any density
     * (SideRailTest). Computed, not measured: the slide-out, the `queued` expansion and a rotation while Now
     * Playing is open shift or clip a measured `boundsInRoot`.
     */
    fun cover(windowWidth: Dp, rtl: Boolean, density: androidx.compose.ui.unit.Density): Rect = with(density) {
        val tabs = 4.dp.roundToPx() + 5 * 48.dp.roundToPx()
        val capsuleHeight = tabs + (height - 244.dp).roundToPx()
        val top = statusTop.roundToPx() + ((safeBottom.roundToPx() - statusTop.roundToPx() - capsuleHeight) / 2f).roundToInt()
        // The hairline (4 above, 1, 3 below), then the 52 dp touch target with the 44 dp cover at its top.
        val coverTop = top + tabs + 4.dp.roundToPx() + 1.dp.roundToPx() + 3.dp.roundToPx()
        val capsule = RailWidth.roundToPx(); val target = 52.dp.roundToPx(); val edge = 44.dp.roundToPx()
        val inset = ((capsule - target) / 2f).roundToInt() + ((target - edge) / 2f).roundToInt()
        val left = if (rtl) windowWidth.roundToPx() - start.roundToPx() - capsule + inset else start.roundToPx() + inset
        Rect(left.toFloat(), coverTop.toFloat(), (left + edge).toFloat(), (coverTop + edge).toFloat())
    }
}

/** The rail in this safe band, or null where even the 304 dp capsule does not fit it: then the shell keeps the dock. */
internal fun railGeometry(statusTop: Dp, safeBottom: Dp, safeStart: Dp): RailGeometry? {
    val band = safeBottom - statusTop
    if (band < RailNoPause) return null
    val pause = band >= RailFull + 16.dp
    return RailGeometry(statusTop, safeBottom, safeStart + 8.dp, if (pause) RailFull else RailNoPause, pause)
}

/**
 * The one place that decides rail or dock (wide-layouts §7): the rail on phone landscape where its capsule fits the safe
 * band, else null and the shell uses the bottom dock as on phone portrait (pages, the offline line, the dock's fold and
 * Now Playing's morph follow). Not the page's insets: the system's.
 */
@Composable
internal fun railGeometry(): RailGeometry? {
    val size = androidx.compose.ui.platform.LocalWindowInfo.current.containerDpSize
    if (io.github.segno_app.android.ui.common.windowShape(size.width, size.height) != io.github.segno_app.android.ui.common.WindowShape.PhoneLandscape) return null
    return railGeometry(io.github.segno_app.android.ui.common.statusBarTop(), size.height - io.github.segno_app.android.ui.common.systemBottom(),
        io.github.segno_app.android.ui.common.systemSafeSides().start)
}

/** Slides the rail out to the start as Now Playing opens ([progress] 0–1, read in the graphics layer). */
internal fun Modifier.railSlide(rtl: Boolean, progress: () -> Float) = graphicsLayer {
    translationX = RailSlide.toPx() * progress() * if (rtl) 1f else -1f
}

/**
 * The rail: the dock's pieces stacked (wide-layouts §7). Five icon tabs (a selectable group; the selected one on the dock's wash, its
 * icon in `accent.text`), a 40 dp hairline, then the [player] (cover, progress, pause). Nothing queued: the player part
 * collapses with the dock's `queued` motion. [modifier] carries the player's slide-out.
 */
@Composable
internal fun SideRail(geometry: RailGeometry, tab: Int, select: (Int) -> Unit, hasItem: Boolean, playback: AccentState,
    modifier: Modifier = Modifier, dockTint: Float = .12f, player: @Composable () -> Unit) {
    val queued by animateFloatAsState(if (hasItem) 1f else 0f,
        tween(if (hasItem) 400 else 300, easing = CubicBezierEasing(.05f, .7f, .1f, 1f)), label = "Rail queue")
    val tint by animateFloatAsState(dockTint, tween(450), label = "Rail courtesy")
    // Centred in the safe band whatever its height (the player part animates in and out).
    Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Top))
        .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Bottom))) {
        // RailGeometry.cover computes the cover's px rect from these sizes and paddings, in this order: keep them in step.
        DockSurface(playback.tinted(tint), modifier.align(Alignment.CenterStart).padding(start = geometry.start).width(RailWidth).testTag("rail")) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Column(Modifier.padding(top = 4.dp).selectableGroup()) {
                    labels.forEachIndexed { index, label ->
                        val press = rememberDockPress { index == tab }
                        Box(Modifier.size(RailWidth, 48.dp)
                            .selectable(index == tab, press.source, indication = null, role = Role.Tab, onClick = { select(index) })
                            .dockFeedback(press, focusRing(press), playback.text, disc = true, width = 52.dp)
                            .semantics { contentDescription = label }.testTag("navLabel-$index"), contentAlignment = Alignment.Center) {
                            if (index == tab) Box(Modifier.size(52.dp, 40.dp).selectedWash(playback, press))
                            Icon(icons[index], null, Modifier.size(24.dp), tint = if (index == tab) playback.text else Ink.secondaryOpaque)
                        }
                    }
                }
                // Nothing queued: the hairline and the player fold away (4 dp under the tabs stay).
                Box(Modifier.height((geometry.height - 244.dp) * queued + 4.dp * (1 - queued)).clipToBounds()
                    .graphicsLayer { alpha = queued }) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.padding(top = 4.dp, bottom = 3.dp).size(40.dp, 1.dp).background(Color.White.copy(alpha = .08f)))
                        player()
                    }
                }
            }
        }
    }
}
