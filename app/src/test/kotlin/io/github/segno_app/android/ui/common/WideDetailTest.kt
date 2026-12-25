package io.github.segno_app.android.ui.common

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.ui.album.AlbumBlockRoles
import io.github.segno_app.android.ui.theme.SegnoType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** wide-layouts §1, §3–§5, §8: the wide detail pages' geometry and type roles. */
class WideDetailTest {
    private fun wide(width: Dp, height: Dp, status: Dp = 24.dp, bottom: Dp = 24.dp, start: Dp = 0.dp, end: Dp = 0.dp, rail: Boolean = true) =
        wideDetail(windowShape(width, height), width, status, height - bottom, start, end, rail)

    @Test fun phonePortraitKeepsTodaysPage() {
        assertNull(wide(412.dp, 915.dp))
        assertNull(wide(599.dp, 400.dp)) // split screen
    }

    @Test fun phoneLandscapeHasTheArtBesideTheColumn() {
        // wide-layouts §7: the page's safe start counts the rail (80); the art starts 16 after the rail's 72.
        val pl = wide(915.dp, 412.dp, start = RailClearance)!!
        assertTrue(pl.beside)
        assertEquals(300.dp, pl.art) // min(300, 388 − 72 − 16)
        assertEquals(72.dp, pl.top)
        assertEquals(88.dp, pl.start)
        assertEquals(24.dp, pl.end)
        assertEquals(32.dp, pl.gap)
        assertEquals(400.dp, pl.columnStart) // the text edge 420, less the lists' 20 dp inset
        assertEquals(0.dp, pl.listStart)
        assertEquals(4.dp, pl.listEnd)
    }

    @Test fun phoneLandscapeWithoutTheRailKeepsTheDocksMargins() {
        // A window too short for the rail has the dock; no rail clearance in the safe start, the start margin is 24.
        val pl = wide(800.dp, 330.dp, rail = false)!!
        assertEquals(24.dp, pl.start)
        assertEquals(24.dp, pl.end)
        assertEquals(24.dp + 48.dp, wide(800.dp, 330.dp, start = 48.dp, rail = false)!!.start)
    }

    @Test fun phoneLandscapeArtShrinksForATallerNavBarInsteadOfClipping() {
        assertEquals(276.dp, wide(915.dp, 412.dp, bottom = 48.dp)!!.art) // 364 − 72 − 16
        assertEquals(248.dp, wide(800.dp, 360.dp, bottom = 24.dp)!!.art) // 336 − 72 − 16
        // A 3-button bar at the side: nothing below, the end edge moves in instead.
        val side = wide(915.dp, 412.dp, bottom = 0.dp, end = 48.dp)!!
        assertEquals(300.dp, side.art)
        assertEquals(72.dp, side.end)
        // A taller status bar moves the top row and the art down; the art shrinks with it.
        val tall = wide(915.dp, 412.dp, status = 32.dp)!!
        assertEquals(80.dp, tall.top)
        assertEquals(292.dp, tall.art)
    }

    /**
     * The status bar is counted once: the top row starts under it, the art under the top row. A 923 × 411 emulator:
     * a 28 dp status bar gives top 76 and art 295; the 52 dp inset that emulator actually reports in landscape (the pinned
     * title's row sat at 52–100 dp) gives top 100 and art 271, as measured.
     */
    @Test fun phoneLandscapeCountsTheStatusBarOnce() {
        val p28 = wide(923.dp, 411.dp, status = 28.dp)!!
        assertEquals(76.dp, p28.top)
        assertEquals(295.dp, p28.art) // 387 − 76 − 16
        val p52 = wide(923.dp, 411.dp, status = 52.dp)!!
        assertEquals(100.dp, p52.top)
        assertEquals(271.dp, p52.art) // 387 − 100 − 16
    }

    @Test fun shortTabletLandscapeShrinksTheArtInsteadOfClippingIt() {
        assertEquals(380.dp, wide(1280.dp, 800.dp)!!.art)
        assertEquals(362.dp, wide(1000.dp, 490.dp)!!.art) // split screen: 466 − 88 − 16
        assertEquals(320.dp, wide(800.dp, 600.dp + 400.dp)!!.art) // tablet portrait keeps its 320 (the list scrolls under it)
    }

    @Test fun tabletLandscapeIs380With48ToTheText() {
        val tl = wide(1280.dp, 800.dp)!!
        assertTrue(tl.beside)
        assertEquals(380.dp, tl.art)
        assertEquals(88.dp, tl.top)
        assertEquals(40.dp, tl.start)
        assertEquals(48.dp, tl.gap)
        assertEquals(448.dp, tl.columnStart) // text edge 468
        assertEquals(20.dp, tl.listEnd)
    }

    @Test fun tabletPortraitStacksTheArtOverAFullWidthList() {
        val tp = wide(800.dp, 1280.dp)!!
        assertFalse(tp.beside)
        assertEquals(320.dp, tp.art)
        assertEquals(32.dp, tp.gap)
        assertEquals(0.dp, tp.columnStart)
        assertEquals(20.dp, tp.listStart) // the rows' 20 dp inset lands on the 40 dp margin
        assertEquals(20.dp, tp.listEnd)
        // Beside the art the album block has 800 − 40 − 320 − 32 − 40 = 368 dp, 288 of text before Play (wide-layouts §3).
        assertEquals(368.dp, 800.dp - tp.start - tp.art - tp.gap - tp.end)
    }

    @Test fun artNeverTakesMoreThanHalfTheRoomLeft() {
        assertEquals(264.dp, wide(640.dp, 800.dp)!!.art) // split-screen tablet: (640 − 80 − 32) / 2
        assertEquals(286.dp, wide(700.dp, 500.dp)!!.art) // a short tablet landscape: (700 − 80 − 48) / 2
    }

    @Test fun pinnedBarKeepsClearOfBackAndTheMenu() {
        val pl = wide(915.dp, 412.dp)!!
        assertEquals(TextInset, pl.barStart) // beside, Back sits over the art column
        assertEquals(68.dp, pl.barEnd) // ⋮'s box ends 12 dp past the 24 dp margin: 24 − 12 + 48 + 8
        val tp = wide(800.dp, 1280.dp)!!
        assertEquals(84.dp, tp.barStart) // after Back: 40 − 12 + 48 + 8
    }

    @Test fun titleRolesPerShape() {
        assertSame(SegnoType.display, detailTitleRole(null))
        assertSame(SegnoType.display, detailTitleRole(WindowShape.PhoneLandscape))
        assertSame(SegnoType.displayWide, detailTitleRole(WindowShape.TabletLandscape))
        assertSame(SegnoType.displayWide, detailTitleRole(WindowShape.TabletPortrait))
        assertEquals(40f, SegnoType.displayWide.fontSize.value)
        assertEquals(44f, SegnoType.displayWide.lineHeight.value)
        assertSame(SegnoType.title2, detailLinkRole(WindowShape.PhoneLandscape))
        assertEquals(18f, detailLinkRole(WindowShape.TabletPortrait).fontSize.value)
        assertEquals(24f, detailLinkRole(WindowShape.TabletPortrait).lineHeight.value)
        assertSame(SegnoType.displayArtist, artistNameRole(WindowShape.PhoneLandscape))
        assertEquals(48f, artistNameRole(WindowShape.TabletLandscape).fontSize.value)
        assertEquals(52f, artistNameRole(WindowShape.TabletLandscape).lineHeight.value)
        assertEquals(AlbumBlockRoles.Phone, AlbumBlockRoles.of(WindowShape.PhoneLandscape))
        assertEquals(AlbumBlockRoles(SegnoType.displayWide, SegnoType.title2Wide), AlbumBlockRoles.of(WindowShape.TabletPortrait))
    }

    @Test fun timelineCoversAre88OnPhoneLandscapeOnly() {
        assertEquals(88.dp, timelineCover(WindowShape.PhoneLandscape))
        assertEquals(112.dp, timelineCover(WindowShape.TabletLandscape))
        assertEquals(112.dp, timelineCover(WindowShape.TabletPortrait))
        assertEquals(112.dp, timelineCover(null))
    }
}
