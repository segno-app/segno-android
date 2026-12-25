package io.github.segno_app.android.ui.player

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.ui.common.WindowShape
import io.github.segno_app.android.ui.common.windowShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** wide-layouts §1 and §6: wide Now Playing's framed cover, controls and Up Next run, and the cover's open/close morph. */
class WideNowPlayingTest {
    private fun np(width: Dp, height: Dp, status: Dp = 24.dp, bottom: Dp = 24.dp, start: Dp = 0.dp, end: Dp = 0.dp) =
        wideNowPlaying(windowShape(width, height), width, status, height - bottom, start, end)

    @Test fun phonePortraitKeepsTheFullBleedSleeve() {
        assertNull(np(412.dp, 915.dp))
        assertNull(np(599.dp, 400.dp)) // split screen
    }

    @Test fun phoneLandscapePutsCover320BesideTheColumn() {
        val pl = np(915.dp, 412.dp)!!
        assertEquals(WindowShape.PhoneLandscape, pl.shape)
        assertEquals(320.dp, pl.cover)
        assertEquals(24.dp, pl.coverStart) // the collapse button sits beside the queue button: 24 as at the end
        assertEquals(46.dp, pl.coverTop) // centred in the safe band 40–372
        assertEquals(356.dp, pl.columnStart) // text at 24 + 320 + 32, less the controls' 20 dp inset
        assertEquals(555.dp, pl.columnWidth) // text 376–891 (24 from the end), plus 20 each side
        assertEquals(46.dp, pl.columnTop) // the title level with the cover's top
        assertEquals(342.dp, pl.columnHeight) // down to the safe bottom
        assertNull(pl.run) // the Up next row sits under the transport
        assertTrue(pl.compact)
        assertTrue(pl.besideTopRow)
    }

    @Test fun phoneLandscapeCoverShrinksForTallerBarsInsteadOfClipping() {
        np(915.dp, 412.dp, status = 48.dp)!!.let { assertEquals(308.dp, it.cover); assertEquals(64.dp, it.coverTop) }
        np(915.dp, 412.dp, bottom = 48.dp)!!.let { assertEquals(308.dp, it.cover); assertEquals(40.dp, it.coverTop) }
        np(915.dp, 412.dp, status = 48.dp, bottom = 48.dp)!!.let { assertEquals(284.dp, it.cover) } // 364 − 16 − 64
    }

    @Test fun phoneLandscapeKeepsRoomForTheControlsAndClearsACutout() {
        val narrow = np(640.dp, 360.dp)!!
        assertEquals(260.dp, narrow.cover) // 616 − 300 − 32 − 24: the column keeps 300 of text
        assertEquals(340.dp, narrow.columnWidth)
        val cutout = np(915.dp, 412.dp, start = 48.dp)!!
        assertEquals(72.dp, cutout.coverStart) // 48 + 24
        assertEquals(320.dp, cutout.cover)
    }

    @Test fun tabletLandscapeIsTheSplitStage() {
        val tl = np(1280.dp, 800.dp)!!
        assertEquals(440.dp, tl.cover)
        assertEquals(164.dp, tl.coverStart) // two 440 halves 72 apart, centred
        assertEquals(42.dp, tl.coverTop) // stage 440 + 16 + 260 centred in the band 40–760
        assertEquals(144.dp, tl.columnStart) // under the cover, its edges
        assertEquals(480.dp, tl.columnWidth)
        assertEquals(498.dp, tl.columnTop)
        assertEquals(WideNowPlaying.Area(656.dp, 42.dp, 480.dp, 716.dp), tl.run) // beside, as tall as the stage
        assertTrue(tl.compact)
        assertFalse(tl.besideTopRow)
    }

    @Test fun tabletLandscapeCoverShrinksForATallerNavBar() {
        val tl = np(1280.dp, 800.dp, bottom = 48.dp)!!
        assertEquals(420.dp, tl.cover) // 696 − 16 − 260
        assertEquals(40.dp, tl.coverTop)
        assertEquals(696.dp, tl.run!!.height)
    }

    @Test fun tabletPortraitStacksCover480OverPortraitControls() {
        val tp = np(800.dp, 1280.dp)!!
        assertEquals(480.dp, tp.cover)
        assertEquals(160.dp, tp.coverStart)
        assertEquals(154.dp, tp.coverTop) // stage 480 + 12 + 480 centred in the band 40–1240
        assertEquals(140.dp, tp.columnStart)
        assertEquals(520.dp, tp.columnWidth)
        assertEquals(646.dp, tp.columnTop)
        assertEquals(480.dp, tp.columnHeight)
        assertNull(tp.run)
        assertFalse(tp.compact) // portrait's 84 dp play button and Up next row
    }

    @Test fun tabletPortraitShrinksTheCoverBeforeTheControls() {
        np(800.dp, 1000.dp)!!.let { assertEquals(454.dp, it.cover); assertEquals(454.dp, it.columnHeight) } // (920 − 12) / 2
        np(640.dp, 800.dp)!!.let { // split screen: the controls keep their 380
            assertEquals(328.dp, it.cover)
            assertEquals(380.dp, it.columnHeight)
            assertEquals(40.dp, it.coverTop)
            assertEquals(156.dp, it.coverStart)
        }
    }

    @Test fun shortTabletLandscapeKeepsTheTransportsWidthUnderASmallCover() {
        val tl = np(1280.dp, 600.dp)!!
        assertEquals(244.dp, tl.cover) // 520 − 16 − 260
        assertEquals(340.dp, tl.columnWidth) // the controls' 300 of text, not the cover's 244 (Transport needs 304)
        assertEquals(284.dp, tl.columnStart) // halves of 300, 72 apart, centred: 304 − 20
        assertEquals(332.dp, tl.coverStart) // centred above its column
        assertEquals(WideNowPlaying.Area(656.dp, 40.dp, 340.dp, 520.dp), tl.run)
    }

    @Test fun smallTabletPortraitKeepsTheTransportsWidthUnderASmallCover() {
        val tp = np(600.dp, 720.dp)!! // 1.2: taller than near square (NearSquareRatio)
        assertEquals(WindowShape.TabletPortrait, tp.shape)
        assertEquals(248.dp, tp.cover) // 640 − 12 − 380
        assertEquals(340.dp, tp.columnWidth) // Transport needs 316
        assertEquals(130.dp, tp.columnStart)
        assertEquals(176.dp, tp.coverStart) // centred above it
    }

    /** Near square (tablet landscape) but too narrow for the split's two columns: stacked as tablet portrait. */
    @Test fun aNarrowNearSquareWindowStacksAndTheFoldKeepsTheSplit() {
        val narrow = np(640.dp, 700.dp)!!
        assertEquals(WindowShape.TabletLandscape, windowShape(640.dp, 700.dp))
        assertEquals(WindowShape.TabletPortrait, narrow.shape)
        assertNull(narrow.run)
        assertEquals("712 of room still splits", WindowShape.TabletLandscape, np(712.dp, 720.dp)!!.shape)
        assertEquals(WindowShape.TabletPortrait, np(711.dp, 720.dp)!!.shape)
        val fold = np(851.dp, 883.dp)!! // the Pixel Fold's inner screen
        assertEquals(WindowShape.TabletLandscape, fold.shape)
        assertEquals(321.5.dp, fold.cover) // (851 − 2 × 68 − 72) / 2
        assertEquals(361.5.dp, fold.columnWidth) // the cover's width of text plus the insets
        assertNotNull(fold.run)
    }

    @Test fun aWindowWithNoRoomForACoverStillMorphsSafely() {
        val tp = np(600.dp, 720.dp, status = 160.dp, bottom = 160.dp)!!
        assertEquals(0.dp, tp.cover)
        assertEquals(340.dp, tp.columnWidth)
        val m = coverMorph(Rect(16f, 300f, 56f, 340f), 8f, Rect(300f, 176f, 300f, 176f), 12f, .5f) // tp's empty cover
        assertTrue(m.scale.isFinite() && m.radius.isFinite() && m.translationX.isFinite())
        val fromNothing = coverMorph(Rect(16f, 300f, 16f, 300f), 8f, Rect(68f, 46f, 388f, 366f), 12f, 0f) // scale 0
        assertTrue(fromNothing.radius.isFinite())
    }

    @Test fun theMorphRunsFromTheSourceRectAndCornerToTheFrame() {
        val mini = Rect(16f, 300f, 56f, 340f)
        val cover = Rect(68f, 46f, 388f, 366f)
        coverMorph(mini, 8f, cover, 12f, 0f).let {
            assertEquals(.125f, it.scale, 1e-6f)
            // Drawn at the mini cover: the layer's left plus the translation, its width scaled.
            assertEquals(16f, cover.left + it.translationX, 1e-4f)
            assertEquals(300f, cover.top + it.translationY, 1e-4f)
            assertEquals(40f, cover.width * it.scale, 1e-4f)
            assertEquals(8f, it.radius * it.scale, 1e-4f) // the mini cover's corner as seen
        }
        coverMorph(mini, 8f, cover, 12f, 1f).let { // at rest: the laid-out frame
            assertEquals(1f, it.scale, 0f); assertEquals(0f, it.translationX, 0f); assertEquals(0f, it.translationY, 0f); assertEquals(12f, it.radius, 0f)
        }
        coverMorph(mini, 8f, cover, 12f, .5f).let {
            assertEquals(180f, cover.width * it.scale, 1e-4f)
            assertEquals(42f, cover.left + it.translationX, 1e-4f)
            assertEquals(10f, it.radius * it.scale, 1e-4f)
        }
    }

    /** Now Playing header spec: only the split stage's album run drops the album from the line under the cover. */
    @Test fun theSplitStagesAlbumRunShowsTheArtistAlone() {
        val albumRun = upNextRun(List(3) { io.github.segno_app.core.playback.QueueEntry("a$it", albumId = "a", trackNumber = it + 1) }, 0)
        val looseRun = upNextRun(List(3) { io.github.segno_app.core.playback.QueueEntry("s$it", albumId = "single-$it") }, 0)
        val split = np(1280.dp, 800.dp)
        assertTrue(split.creditIsArtistOnly(albumRun))
        assertFalse(split.creditIsArtistOnly(looseRun))
        assertFalse(split.creditIsArtistOnly(null))
        for (other in listOf(np(915.dp, 412.dp), np(800.dp, 1280.dp), np(640.dp, 700.dp), np(412.dp, 915.dp)))
            assertFalse("${other?.shape}", other.creditIsArtistOnly(albumRun))
    }

    @Test fun theMiniCoverSitsAtTheRowsStartEdge() {
        assertEquals(Rect(108f, 308f, 148f, 348f), miniCoverRect(100f..700f, 300f, rtl = false, inset = 8f, edge = 40f))
        assertEquals(Rect(652f, 308f, 692f, 348f), miniCoverRect(100f..700f, 300f, rtl = true, inset = 8f, edge = 40f))
    }
}
