package io.github.segno_app.android.ui.theme

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The tablet-landscape height the backdrops are tuned for: no backdrop is sized shorter. */
internal val BackdropMinHeight = 800.dp

/**
 * Home's and Now Playing's backdrop shapes (phone landscape like the tablet, not a redesign). Today's
 * recipe, but every height-based size reads [tall], the window's height floored at [BackdropMinHeight]. A window at
 * least 800 dp tall (a phone in portrait, a tablet either way) is exactly as before; a shorter one (a phone in landscape,
 * a small phone, split screen) gets the tablet's absolute heights: a 412 dp phone in landscape gets them instead of Home's
 * 778 × 140 dp band and its 255 dp cover slice. Pages keep their 640 dp dye.
 */
internal data class BackdropGeometry(val width: Dp, val height: Dp) {
    /** The height every height-based size reads. */
    val tall: Dp get() = maxOf(height, BackdropMinHeight)

    /** Home's corner glow: an oval on the top edge. */
    val homeGlowCenterX: Dp get() = width * .18f
    val homeGlowRadiusX: Dp get() = width * .85f
    val homeGlowRadiusY: Dp get() = tall * .34f

    /** Home's darkening: 35 % [Base] at [fadeMiddle], [Base] from [fadeEnd]. */
    val fadeMiddle: Dp get() = tall * .4f
    val fadeEnd: Dp get() = tall * .78f

    /**
     * Home's blurred cover, 1.3 w × 0.62 tall at ([homeCoverX], [homeCoverY]). The x is where it was always drawn:
     * Compose centred the 1.3 w box in the window (−0.15 w) before its own −0.15 w offset.
     */
    val homeCoverWidth: Dp get() = width * 1.3f
    val homeCoverHeight: Dp get() = tall * .62f
    val homeCoverX: Dp get() = width * -.3f
    val homeCoverY: Dp get() = tall * -.12f

    /** Now Playing's glow: an oval on the top edge, gone by 70 % of its radii. */
    val playerGlowCenterX: Dp get() = width * .2f
    val playerGlowRadiusX: Dp get() = width * .9f
    val playerGlowRadiusY: Dp get() = tall * .5f
}
