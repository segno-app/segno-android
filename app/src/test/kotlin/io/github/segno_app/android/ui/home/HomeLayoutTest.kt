package io.github.segno_app.android.ui.home

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.ui.common.PageSides
import io.github.segno_app.android.ui.common.RailClearance
import io.github.segno_app.android.ui.common.WindowShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Home's layout per window shape: wide-layouts §1 margins and §6 Home. */
class HomeLayoutTest {
    private data class Numbers(val content: Dp, val wall: Pair<Int, Dp>, val big: Dp, val shelf: Pair<Int, Dp>, val best: Pair<Int, Dp>, val playlists: Pair<Int, Int>)

    private fun numbers(page: Dp, shape: WindowShape, rail: Boolean = false) = HomeLayout.of(page, shape, rail).run {
        Numbers(page - start - end, wallColumns to wallTile, heroSize, shelfColumns to shelfCover, highlightColumns to highlightCover, playlistColumns to playlistRows)
    }

    @Test fun phonePortraitKeepsThreeColumnsAt66() {
        assertEquals(Numbers(380.dp, 3 to 66.dp, 144.dp, 3 to 113.dp, 4 to 83.dp, 1 to 4), numbers(412.dp, WindowShape.PhonePortrait))
    }

    @Test fun phoneLandscapeBesideTheRailIsSevenAt78() {
        // The page is the window less the rail's clearance: 915 − 80.
        assertEquals(Numbers(803.dp, 7 to 78.dp, 168.dp, 5 to 144.dp, 7 to 101.dp, 2 to 3),
            numbers(915.dp - RailClearance, WindowShape.PhoneLandscape, rail = true))
        assertEquals("two columns, 36 apart", 383.dp, HomeLayout.of(835.dp, WindowShape.PhoneLandscape, true).playlistColumnWidth)
    }

    @Test fun phoneLandscapeOnTheDockKeeps24AtBothSides() {
        assertEquals(Numbers(867.dp, 7 to 85.dp, 182.dp, 5 to 157.dp, 8 to 94.dp, 2 to 3), numbers(915.dp, WindowShape.PhoneLandscape))
    }

    @Test fun tabletLandscapeIsElevenAt81() {
        assertEquals(Numbers(1200.dp, 11 to 81.dp, 174.dp, 7 to 154.dp, 11 to 94.dp, 2 to 3), numbers(1280.dp, WindowShape.TabletLandscape))
    }

    @Test fun tabletPortrait() {
        assertEquals(Numbers(720.dp, 6 to 79.dp, 170.dp, 5 to 128.dp, 7 to 89.dp, 2 to 3), numbers(800.dp, WindowShape.TabletPortrait))
    }

    @Test fun marginsPerWindowShape() {
        assertEquals(PageSides(16.dp, 16.dp), HomeLayout.margins(WindowShape.PhonePortrait, rail = false))
        assertEquals("beside the rail: 8 after its 80, 88 from the edge", PageSides(8.dp, 24.dp),
            HomeLayout.margins(WindowShape.PhoneLandscape, rail = true))
        assertEquals("the dock fallback", PageSides(24.dp, 24.dp), HomeLayout.margins(WindowShape.PhoneLandscape, rail = false))
        assertEquals(PageSides(40.dp, 40.dp), HomeLayout.margins(WindowShape.TabletLandscape, rail = false))
        assertEquals(PageSides(40.dp, 40.dp), HomeLayout.margins(WindowShape.TabletPortrait, rail = false))
        HomeLayout.of(835.dp, WindowShape.PhoneLandscape, true).run { assertEquals(8.dp to 24.dp, start to end) }
        // A 640 dp phone-landscape window beside the rail is a 560 dp page; its end margin stays 24, not 16.
        HomeLayout.of(560.dp, WindowShape.PhoneLandscape, true).run { assertEquals(8.dp to 24.dp, start to end) }
    }

    @Test fun theLeadPageAndLaterPagesFillTheWidthWithoutOverflowing() {
        for (width in 300..2400 step 7) {
            val layout = HomeLayout.of(width.dp, if (width < 600) WindowShape.PhonePortrait else WindowShape.TabletLandscape, false)
            val gap = HomeLayout.WALL_GAP
            val tile = layout.wallTile.value
            val lead = layout.heroSize.value + gap + layout.wallColumns * (tile + gap) - gap
            val full = (layout.wallColumns + 2) * (tile + gap) - gap
            assertEquals("lead = 2 tiles + gap at $width", 2 * tile + gap, layout.heroSize.value)
            assertEquals("a later page is as wide as page 1 at $width", lead, full)
            val content = width - layout.start.value - layout.end.value
            assertTrue("fits at $width", full <= content)
            assertTrue("under 1 dp a tile left over at $width", content - full < layout.wallColumns + 2)
            assertTrue("at least three columns at $width", layout.wallColumns >= 3)
            assertTrue("no tile past 94 at $width", tile < 94f)
        }
    }

    /**
     * Best New (pre6, Pixel Tablet): two rows of the fewest columns whose cover is at most 104, filling the content; the
     * list of [HomeLayout.HIGHLIGHT_LIMIT] in whole pages, at most four. Tablet landscape is 11 × 94, not portrait's 7 × 89.
     */
    @Test fun bestNewColumnsCoverAndPagesPerWindowShape() {
        data class Best(val columns: Int, val cover: Dp, val page: Int, val pages: Int)
        fun best(page: Dp, shape: WindowShape, rail: Boolean = false) = HomeLayout.of(page, shape, rail).run {
            Best(highlightColumns, highlightCover, highlightPage, bestNewPaging.run { pages(shown(HomeLayout.HIGHLIGHT_LIMIT)) })
        }
        assertEquals("tablet landscape", Best(11, 94.dp, 22, 2), best(1280.dp, WindowShape.TabletLandscape))
        assertEquals("tablet portrait", Best(7, 89.dp, 14, 4), best(800.dp, WindowShape.TabletPortrait))
        assertEquals("phone portrait", Best(4, 83.dp, 8, 4), best(412.dp, WindowShape.PhonePortrait))
        assertEquals("phone landscape beside the rail", Best(7, 101.dp, 14, 4), best(915.dp - RailClearance, WindowShape.PhoneLandscape, rail = true))
        assertEquals("phone landscape on the dock", Best(8, 94.dp, 16, 3), best(915.dp, WindowShape.PhoneLandscape))
    }

    @Test fun bestNewFillsTheContentWidthAtEveryWidth() {
        for (width in 300..2600 step 5) for (shape in WindowShape.entries) {
            val layout = HomeLayout.of(width.dp, shape, false)
            val content = maxOf(width - layout.start.value - layout.end.value, 200f)
            val gap = HomeLayout.HIGHLIGHT_COLUMN_GAP
            val row = layout.highlightColumns * layout.highlightCover.value + (layout.highlightColumns - 1) * gap
            assertTrue("fits at $width $shape", row <= content)
            assertTrue("under 1 dp a column left over at $width $shape", content - row < layout.highlightColumns)
            assertTrue("no cover past 104 at $width $shape", layout.highlightCover.value <= HomeLayout.HIGHLIGHT_COVER_MAX)
            assertTrue("at least four columns at $width $shape", layout.highlightColumns >= HomeLayout.HIGHLIGHT_COLUMNS_MIN)
        }
    }

    @Test fun pageOneHoldsTheWallBesideTheLeadLaterPagesTwoColumnsMore() {
        val phone = HomeLayout.of(412.dp, WindowShape.PhonePortrait, false)
        assertEquals(6, phone.wallFirstPage)
        assertEquals(10, phone.wallPage)
        val paging = phone.recentPaging
        assertEquals("the lead and six beside it, then ten a page", ShelfPaging(7, 10), paging)
        assertEquals(listOf(1, 1, 2, 2, 3), listOf(1, 7, 8, 17, 18).map(paging::pages))
        assertEquals("item 0 is the lead", 0..6, paging.items(0))
        assertEquals(7..16, paging.items(1))
        assertEquals(17..26, paging.items(2))
    }

    private val wide = listOf(
        "360 phone portrait" to HomeLayout.of(360.dp, WindowShape.PhonePortrait, false),
        "412 phone portrait" to HomeLayout.of(412.dp, WindowShape.PhonePortrait, false),
        "phone landscape beside the rail" to HomeLayout.of(915.dp - RailClearance, WindowShape.PhoneLandscape, true),
        "851 fold" to HomeLayout.of(851.dp, WindowShape.TabletLandscape, false),
        "800 tablet portrait" to HomeLayout.of(800.dp, WindowShape.TabletPortrait, false),
        "1280 tablet landscape" to HomeLayout.of(1280.dp, WindowShape.TabletLandscape, false),
    )

    /** Whole pages only: at 412, 24 read (the playing album and the lead out: 6 + 10 + 6) never show a last page of 5 + 1. */
    @Test fun recentlyPlayedShowsWholePagesFromItsLimit() {
        // Shown albums (the lead included) and pages, with the playing album out of the wall.
        val shown = wide.map { (name, layout) -> name to layout.recentPaging.run { shown(HomeLayout.RECENT_LIMIT - 1).let { it to pages(it) } } }
        assertEquals(listOf("360 phone portrait" to (37 to 4), "412 phone portrait" to (37 to 4),
            "phone landscape beside the rail" to (51 to 3), "851 fold" to (61 to 4), "800 tablet portrait" to (61 to 4),
            "1280 tablet landscape" to (49 to 2)), shown)
        assertEquals("a 22-tile wall: page 3 is dropped, not shown as 5 + 1", 17, HomeLayout.of(412.dp, WindowShape.PhonePortrait, false).recentPaging.shown(23))
    }

    @Test fun newInLibraryAndBestNewShowWholePagesAtMostFour() {
        val new = wide.map { (name, layout) -> name to layout.newPaging.run { shown(24).let { it to pages(it) } } }
        assertEquals(listOf("360 phone portrait" to (8 to 4), "412 phone portrait" to (12 to 4),
            "phone landscape beside the rail" to (20 to 4), "851 fold" to (20 to 4), "800 tablet portrait" to (20 to 4),
            "1280 tablet landscape" to (21 to 3)), new)
        val best = wide.map { (name, layout) -> name to layout.bestNewPaging.run { shown(HomeLayout.HIGHLIGHT_LIMIT).let { it to pages(it) } } }
        assertEquals(listOf("360 phone portrait" to (32 to 4), "412 phone portrait" to (32 to 4),
            "phone landscape beside the rail" to (56 to 4), "851 fold" to (56 to 4), "800 tablet portrait" to (56 to 4),
            "1280 tablet landscape" to (44 to 2)), best)
    }

    @Test fun aSmallLibraryKeepsWhatItHasOnOnePage() {
        val paging = HomeLayout.of(412.dp, WindowShape.PhonePortrait, false).bestNewPaging // 8 a page
        assertEquals("nothing", 0 to 0, paging.shown(0).let { it to paging.pages(it) })
        assertEquals("fewer than a page: all of them", 5 to 1, paging.shown(5).let { it to paging.pages(it) })
        assertEquals("exactly one page", 8 to 1, paging.shown(8).let { it to paging.pages(it) })
        assertEquals("1.5 pages: one page", 8 to 1, paging.shown(12).let { it to paging.pages(it) })
        assertEquals("more than four pages: four", 32 to 4, paging.shown(100).let { it to paging.pages(it) })
        val recent = HomeLayout.of(412.dp, WindowShape.PhonePortrait, false).recentPaging
        assertEquals("the lead alone", 1 to 1, recent.shown(1).let { it to recent.pages(it) })
        assertEquals("the lead and part of a wall", 4 to 1, recent.shown(4).let { it to recent.pages(it) })
        assertEquals("page 1 and half a page: page 1", 7 to 1, recent.shown(12).let { it to recent.pages(it) })
    }

    /** Playlists: every playlist up to four pages' worth, the last page part full: 6 on a phone is 4 + 2. */
    @Test fun playlistsKeepAPartFullLastPageUpToFourPages() {
        val phone = HomeLayout.of(412.dp, WindowShape.PhonePortrait, false).playlistPaging // four a page
        assertEquals(listOf(0, 3, 4, 6, 9, 16, 16), listOf(0, 3, 4, 6, 9, 16, 40).map(phone::upToMaxPages))
        assertEquals(listOf(0, 1, 1, 2, 3, 4, 4), listOf(0, 3, 4, 6, 9, 16, 40).map { phone.pages(phone.upToMaxPages(it)) })
        assertEquals("4 + 2", listOf(4..7), listOf(phone.items(1)))
        val tablet = HomeLayout.of(1280.dp, WindowShape.TabletLandscape, false).playlistPaging // two columns of three
        assertEquals(listOf(7, 24), listOf(7, 40).map(tablet::upToMaxPages))
    }

    /**
     * With a library larger
     * than the limits, every page of Recently Played and Best New is full, there are two to four of them, at every width
     * and window shape.
     */
    @Test fun theTwoRowShelvesFillTwoToFourWholePagesAtEveryWidth() {
        for (width in 320..1600 step 8) for (shape in WindowShape.entries) for (rail in listOf(false, true)) {
            if (rail && shape != WindowShape.PhoneLandscape) continue
            val layout = HomeLayout.of(width.dp, shape, rail)
            val at = "$width $shape${if (rail) " rail" else ""}"
            // With the playing album (out of the wall) or without.
            for (available in listOf(HomeLayout.RECENT_LIMIT - 1, HomeLayout.RECENT_LIMIT)) layout.recentPaging.run {
                val shown = shown(available)
                assertTrue("Recently Played pages full at $at", shown >= first && (shown - first) % size == 0)
                assertTrue("Recently Played two to four pages at $at", pages(shown) in 2..HomeLayout.MAX_PAGES)
            }
            layout.bestNewPaging.run {
                val shown = shown(HomeLayout.HIGHLIGHT_LIMIT)
                assertTrue("Best New pages full at $at", shown % size == 0)
                assertTrue("Best New two to four pages at $at", pages(shown) in 2..HomeLayout.MAX_PAGES)
            }
            layout.newPaging.run {
                val shown = shown(100)
                assertTrue("New in Library whole pages at $at", (shown - first) % size == 0 && pages(shown) <= HomeLayout.MAX_PAGES)
            }
            layout.playlistPaging.run { assertEquals("Playlists four pages at $at", HomeLayout.MAX_PAGES, pages(upToMaxPages(100))) }
        }
    }

    /**
     * A rotate or a fold: the pager goes to the page holding the album that led the page it was on, never
     * past the new last page; every page there is whole, as every page is.
     */
    @Test fun aLayoutChangeKeepsTheLeadingAlbumInView() {
        val phone = HomeLayout.of(412.dp, WindowShape.PhonePortrait, false).recentPaging      // 7, then 10
        val tablet = HomeLayout.of(1280.dp, WindowShape.TabletLandscape, false).recentPaging  // 23, then 26
        val phonePages = phone.pages(phone.shown(65))
        val tabletPages = tablet.pages(tablet.shown(65))
        assertEquals(4 to 2, phonePages to tabletPages)
        // Phone pages lead with items 0, 7, 17, 27: on the tablet they are on pages 0, 0, 0 and 1.
        assertEquals(listOf(0, 7, 17, 27), (0 until phonePages).map(phone::firstItem))
        assertEquals(listOf(0, 0, 0, 1), (0 until phonePages).map { tablet.pageAfterChange(phone.firstItem(it), it, tabletPages) })
        assertEquals("never past the last page", 1, tablet.pageFor(60, tabletPages))
        for (page in 0 until phonePages) {
            val target = tablet.pageAfterChange(phone.firstItem(page), page, tabletPages)
            assertTrue(target in 0 until tabletPages)
            assertTrue("the leading album is on the new page, or the new last page", phone.firstItem(page) in tablet.items(target) || target == tabletPages - 1)
        }
    }

    /** An empty shelf (loading, the first frame after process death) keeps its saved page. */
    @Test fun anEmptyShelfKeepsItsSavedPage() {
        val phone = HomeLayout.of(412.dp, WindowShape.PhonePortrait, false).recentPaging
        assertEquals(3, phone.pageAfterChange(lead = 27, current = 3, pages = 0))
        assertEquals("the items back: the same page", 3, phone.pageAfterChange(lead = 27, current = 3, pages = 4))
    }

    /**
     * Rotating there and back returns to the same page. The lead stays while its page holds it (or
     * while the narrower layout's last page stops short of it), so it doesn't drift to each new page's first item.
     */
    @Test fun aRotateThereAndBackReturnsToTheSamePage() {
        fun paging(width: Int, shape: WindowShape, rail: Boolean = false) = HomeLayout.of(width.dp, shape, rail).recentPaging
        val portrait = paging(412, WindowShape.PhonePortrait)
        val others = listOf(paging(835, WindowShape.PhoneLandscape, rail = true), paging(851, WindowShape.TabletLandscape),
            paging(1280, WindowShape.TabletLandscape), paging(1600, WindowShape.TabletLandscape))
        /** One layout change: the page the pager goes to and the lead after it settles there. */
        fun change(to: ShelfPaging, lead: Int, current: Int): Pair<Int, Int> {
            val pages = to.pages(to.shown(65))
            val page = to.pageAfterChange(lead, current, pages)
            return page to to.leadOn(lead, page, pages)
        }
        for (other in others) for (page in 0 until 4) {
            var lead = portrait.firstItem(page)
            var current = page
            repeat(3) {
                change(other, lead, current).let { (p, l) -> current = p; lead = l }
                change(portrait, lead, current).let { (p, l) -> current = p; lead = l }
                assertEquals("portrait page $page via $other", page, current)
            }
        }
        // 412 page 4 (lead 27) to phone landscape beside the rail (15, then 18): page 2; back: page 4, not page 2.
        val rail = others[0]
        assertEquals(1 to 27, change(rail, 27, 3))
        assertEquals(3 to 27, change(portrait, 27, 1))
        // Past the last page's end the lead stays (only there); swiping elsewhere takes that page's first item.
        assertEquals(60, portrait.leadOn(60, 3, 4))
        assertEquals(17, portrait.leadOn(60, 2, 4))
        assertEquals(17, portrait.leadOn(27, 2, 4))
    }

    @Test fun playlistsReserveOnlyTheRowsTheyShow() {
        val phone = HomeLayout.of(412.dp, WindowShape.PhonePortrait, false)
        val tablet = HomeLayout.of(1280.dp, WindowShape.TabletLandscape, false)
        assertEquals(listOf(0, 1, 3, 4, 4), listOf(0, 1, 3, 4, 9).map { playlistRowsShown(it, phone) })
        assertEquals("two columns of three", listOf(1, 2, 3, 3), listOf(1, 2, 4, 9).map { playlistRowsShown(it, tablet) })
        assertEquals(8, phone.highlightPage)
        assertEquals(4, phone.playlistPage)
    }
}
