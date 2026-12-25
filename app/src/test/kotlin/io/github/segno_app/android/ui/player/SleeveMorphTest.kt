package io.github.segno_app.android.ui.player

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec M1: phone portrait's sleeve opens from and closes onto the mini player's cover, wherever the dock puts the row. */
class SleeveMorphTest {
    private val width = 412f
    private val sleeve = 412f

    @Test fun theMorphStartsAtTheMiniCoverOfAFoldedDock() {
        // Folded dock: the 48 px tab chip sits before the mini row, which then starts at 8 + 48 (LTR) or ends 56 in (RTL).
        val ltr = miniCoverRect(56f..404f, 700f, rtl = false, inset = 8f, edge = 40f)
        val rtl = miniCoverRect(8f..356f, 700f, rtl = true, inset = 8f, edge = 40f)
        for (cover in listOf(ltr, rtl)) sleeveMorph(cover, 8f, width, sleeve, 0f).let {
            assertEquals(cover.left, it.translationX, 1e-4f)
            assertEquals(cover.top, it.translationY, 1e-4f)
            assertEquals(cover.width, width * it.scaleX, 1e-4f)
            assertEquals(cover.height, sleeve * it.scaleY, 1e-4f)
            assertEquals(8f, it.radiusX * it.scaleX, 1e-4f) // the mini cover's corner as seen
            assertEquals(8f, it.radiusY * it.scaleY, 1e-4f)
        }
        assertEquals(64f, ltr.left, 0f)
        assertEquals(308f, rtl.left, 0f)
    }

    @Test fun atRestTheSleeveIsLaidOutUntransformed() {
        val m = sleeveMorph(Rect(16f, 708f, 56f, 748f), 8f, width, 300f, 1f)
        assertEquals(SleeveMorph(1f, 1f, 0f, 0f, 0f, 0f), m)
    }

    @Test fun aZeroMeasureOrAnEmptySourceStaysFinite() {
        val cover = Rect(16f, 708f, 56f, 748f)
        assertEquals(SleeveMorph(1f, 1f, 0f, 0f, 0f, 0f), sleeveMorph(cover, 8f, 0f, sleeve, .5f))
        assertEquals(SleeveMorph(1f, 1f, 0f, 0f, 0f, 0f), sleeveMorph(cover, 8f, width, 0f, .5f))
        sleeveMorph(Rect(16f, 708f, 16f, 708f), 8f, width, sleeve, 0f).let { // scale 0
            assertEquals(0f, it.radiusX, 0f); assertEquals(0f, it.radiusY, 0f)
            assertTrue(it.scaleX.isFinite() && it.scaleY.isFinite())
        }
    }
}
