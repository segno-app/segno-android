package io.github.segno_app.android.ui.shell

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.ui.common.PageSides
import io.github.segno_app.android.ui.common.pageSides
import io.github.segno_app.android.ui.player.coverMorph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** wide-layouts §7: the rail's geometry on phone landscape, the page insets beside it and Now Playing's open from its cover. */
class SideRailTest {
    private val density = Density(1f)
    private fun fits(statusTop: Dp, safeBottom: Dp, safeStart: Dp) = railGeometry(statusTop, safeBottom, safeStart)!!

    /** The rail only where its 304 dp capsule fits the safe band; below, the shell keeps the dock (null). */
    @Test fun railOrDockSwitchesAtA304DpBand() {
        assertNull("303: the dock", railGeometry(statusTop = 52.dp, safeBottom = 355.dp, safeStart = 0.dp))
        val edge = railGeometry(statusTop = 52.dp, safeBottom = 356.dp, safeStart = 0.dp)!! // 304: the rail, no pause
        assertFalse(edge.pause)
        assertEquals(304.dp, edge.height)
        val tight = fits(52.dp, 423.dp, 0.dp) // 371: still without pause
        assertFalse(tight.pause)
        val full = fits(52.dp, 424.dp, 0.dp) // 372: with pause
        assertTrue(full.pause)
        assertEquals(356.dp, full.height)
        // The start inset never decides it.
        assertNull(railGeometry(52.dp, 355.dp, safeStart = 48.dp))
    }

    @Test fun fullRailIsCentredInTheSafeBand() {
        // A 412 dp phone: a 24 dp status bar and a 16 dp gesture bar leave a 372 dp band, just enough for the pause button.
        val rail = fits(statusTop = 24.dp, safeBottom = 396.dp, safeStart = 0.dp)
        assertTrue(rail.pause)
        assertEquals(356.dp, rail.height)
        assertEquals(284f, rail.cover(915.dp, rtl = false, density).top) // capsule at 24 + (372 − 356) / 2 = 32, cover 252 below
        assertEquals(8.dp, rail.start)
    }

    @Test fun pauseDropsOutUnderA372DpBand() {
        val rail = fits(statusTop = 24.dp, safeBottom = 395.dp, safeStart = 0.dp) // 371
        assertFalse(rail.pause)
        assertEquals(304.dp, rail.height)
        assertEquals(310f, rail.cover(915.dp, rtl = false, density).top) // capsule at 24 + round((371 − 304) / 2) = 58, cover 252 below
        // A taller status bar and a 48 dp nav bar: 412 − 52 − 48 = 312.
        assertFalse(fits(52.dp, 364.dp, 0.dp).pause)
    }

    @Test fun startsEightPastTheSystemStartInsetOnEitherSide() {
        // The cutout at the start (rotated one way) pushes the rail in; at the end (the other way) it doesn't.
        assertEquals(56.dp, fits(24.dp, 396.dp, safeStart = 48.dp).start)
        assertEquals(8.dp, fits(24.dp, 396.dp, safeStart = 0.dp).start)
    }

    @Test fun coverRectIsMirroredInRtl() {
        val rail = fits(24.dp, 396.dp, 0.dp)
        // 10 in from the capsule's sides, 252 below its top (4 + five 48 dp tabs + 8).
        assertEquals(Rect(18f, 284f, 62f, 328f), rail.cover(915.dp, rtl = false, density))
        // RTL: the rail stays on the start side, the right edge: 915 − 8 − 64 + 10.
        assertEquals(Rect(853f, 284f, 897f, 328f), rail.cover(915.dp, rtl = true, density))
        val inset = fits(24.dp, 396.dp, 48.dp)
        assertEquals(805f, inset.cover(915.dp, rtl = true, density).left) // 915 − 56 − 64 + 10
    }

    /**
     * The cover's px rect at real densities, worked out by hand from whole-px child sizes (each rounded on its own) and one
     * rounded centring. Pins the arithmetic only.
     */
    @Test fun coverRectRoundsEachChildToPx() {
        // 2.625×: status 63 px, a 1083 px window, 42 px below. Capsule 11 + 5 × 126 + 294 = 935 in a 978 band: top 63 + 22;
        // the cover 11 + 630 + 11 + 3 + 8 = 663 lower, at 748 (the dp sum gives 746.25). Across: 21 + 16 + 11.
        val p2 = Density(2.625f)
        val rail2 = fits((63 / 2.625f).dp, ((1083 - 42) / 2.625f).dp, 0.dp)
        assertEquals(Rect(48f, 748f, 164f, 864f), rail2.cover((2404 / 2.625f).dp, rtl = false, p2))
        assertEquals(2242f, rail2.cover((2404 / 2.625f).dp, rtl = true, p2).left) // 2404 − 21 − 168 + 27
        // 3×: every size is whole px already, so it is the dp rect times 3.
        val rail3 = fits(24.dp, 396.dp, 0.dp)
        assertEquals(Rect(54f, 852f, 186f, 984f), rail3.cover(916.dp, rtl = false, Density(3f)))
        assertEquals(2562f, rail3.cover(916.dp, rtl = true, Density(3f)).left) // 2748 − 24 − 192 + 30
    }

    @Test fun pageInsetsCountTheRailOnceAtTheStart() {
        assertEquals(PageSides(80.dp, 48.dp), pageSides(PageSides(0.dp, 48.dp), rail = true))
        assertEquals(PageSides(128.dp, 0.dp), pageSides(PageSides(48.dp, 0.dp), rail = true))
        assertEquals(PageSides(48.dp, 0.dp), pageSides(PageSides(48.dp, 0.dp), rail = false))
    }

    @Test fun nowPlayingOpensFromTheRailCover() {
        val from = fits(24.dp, 396.dp, 0.dp).cover(915.dp, rtl = false, density)
        val to = Rect(88f, 72f, 408f, 392f) // a 320 dp framed cover
        val start = coverMorph(from, 8f, to, 12f, 0f)
        // Closed: the open cover scaled and moved onto the rail's 44 dp cover, with its 8 dp corners.
        assertEquals(44f, to.width * start.scale, 1e-3f)
        assertEquals(from.left - to.left, start.translationX, 1e-3f)
        assertEquals(from.top - to.top, start.translationY, 1e-3f)
        assertEquals(8f, start.radius * start.scale, 1e-3f)
        val open = coverMorph(from, 8f, to, 12f, 1f)
        assertEquals(1f, open.scale, 1e-6f)
        assertEquals(0f, open.translationX, 1e-6f)
        assertEquals(12f, open.radius, 1e-6f)
    }
}
