package io.github.segno_app.android.ui.theme

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phone landscape like the tablet, not a redesign. Today's recipe with the height floored at 800 dp:
 * windows at least 800 dp tall (phone portrait, both tablet orientations) exactly as before (the old formulas, written out below), a 412 dp phone in
 * landscape with the tablet's heights instead of Home's 778 × 140 dp band.
 */
class BackdropGeometryTest {
    private fun assertDp(message: String, expected: Float, actual: Dp) = assertEquals(message, expected, actual.value, .01f)

    /** Before this change, every size read from the window's own width and height. */
    private fun assertAsBefore(w: Float, h: Float) = with(BackdropGeometry(w.dp, h.dp)) {
        val at = "${w.toInt()} × ${h.toInt()}: "
        assertDp(at + "Home glow centre 0.18 w", .18f * w, homeGlowCenterX)
        assertDp(at + "Home glow 0.85 w across", .85f * w, homeGlowRadiusX)
        assertDp(at + "Home glow 0.34 h down", .34f * h, homeGlowRadiusY)
        assertDp(at + "Home darkening 35 % at 0.4 h", .4f * h, fadeMiddle)
        assertDp(at + "Home darkening Base at 0.78 h", .78f * h, fadeEnd)
        assertDp(at + "Home cover 1.3 w", 1.3f * w, homeCoverWidth)
        assertDp(at + "Home cover 0.62 h", .62f * h, homeCoverHeight)
        assertDp(at + "Home cover at −0.3 w (centred −0.15 w, then −0.15 w)", -.3f * w, homeCoverX)
        assertDp(at + "Home cover at −0.12 h", -.12f * h, homeCoverY)
        assertDp(at + "Now Playing glow centre 0.2 w", .2f * w, playerGlowCenterX)
        assertDp(at + "Now Playing glow 0.9 w across", .9f * w, playerGlowRadiusX)
        assertDp(at + "Now Playing glow 0.5 h down", .5f * h, playerGlowRadiusY)
    }

    @Test fun windowsAtLeast800TallExactlyAsBefore() {
        assertAsBefore(412f, 915f)   // phone portrait
        assertAsBefore(1280f, 800f)  // tablet landscape, the reference height
        assertAsBefore(800f, 1280f)  // tablet portrait
    }

    /** Beside the rail and with the dock alike: the backdrop is the whole window either way. */
    @Test fun phoneLandscapeGetsTheTabletsHeights() = with(BackdropGeometry(915.dp, 412.dp)) {
        assertDp("sized as 800 tall", 800f, tall)
        assertDp("Home glow down, was 140", 272f, homeGlowRadiusY)
        assertDp("Home glow across, as before", 777.75f, homeGlowRadiusX)
        assertDp("Home glow centre, as before", 164.7f, homeGlowCenterX)
        assertDp("Home cover height, was 255", 496f, homeCoverHeight)
        assertDp("Home cover width, as before", 1189.5f, homeCoverWidth)
        assertDp("Home cover y, was −49", -96f, homeCoverY)
        assertDp("Home cover x, as before", -274.5f, homeCoverX)
        assertDp("Home darkening 35 %, was 165", 320f, fadeMiddle)
        assertDp("Home darkening Base, was 321", 624f, fadeEnd)
        assertDp("Now Playing glow down, was 206", 400f, playerGlowRadiusY)
        assertDp("Now Playing glow across, as before", 823.5f, playerGlowRadiusX)
        // Each glow's rect is [tall] high before its squash: it holds the whole gradient (radius across, Now Playing's ends at
        // 70 %), so the glow fades out inside it instead of ending in a hard line at the window's height.
        assertTrue("Home glow fades out inside its rect", homeGlowRadiusX <= tall)
        assertTrue("Now Playing glow fades out inside its rect", playerGlowRadiusX * .7f <= tall)
    }

    @Test fun theFloorIsTheApprovedTabletHeight() {
        assertEquals(800f, BackdropMinHeight.value)
        for (h in 200..2000 step 10) assertDp("height $h", maxOf(h, 800).toFloat(), BackdropGeometry(400.dp, h.dp).tall)
    }
}
