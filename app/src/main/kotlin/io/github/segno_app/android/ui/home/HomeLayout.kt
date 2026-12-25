package io.github.segno_app.android.ui.home

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.segno_app.android.ui.common.WindowShape
import io.github.segno_app.android.ui.common.pageMargins
import io.github.segno_app.android.ui.common.shapeMargin
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Home's layout from the page width and the window's shape (wide-layouts §1 and §6).
 * Gaps never stretch, a cover is never cut.
 *
 * - Margins: 16 on a phone in portrait, 24 on phone landscape (beside the rail 8 after its clearance: 88 from the edge),
 *   40 on tablets.
 * - Recently Played (the lead page): page 1 is the lead tile (the big cover, `2 × tile + 12`) and a wall of
 *   two rows beside it; every later page is a full grid of `columns + 2` at the same tile. Columns as at a 76 tile
 *   (at least three), then the tile fills the block exactly: phone portrait 3 × 2 at 66, phone landscape beside the rail
 *   7 × 2 at 78, tablet landscape 11 × 2 at 81.
 * - New in Library: the fewest columns whose cover is at most 160, 20 between.
 * - Best New: two rows by the same rule at most 104, 16 between columns, 12 between rows, at least four columns.
 * - Playlists: two columns of three rows, 36 apart, from content 660; else one column of four.
 * - Paging: the cover shelves show whole pages only, at most [MAX_PAGES], one dot a page ([ShelfPaging]);
 *   Playlists every playlist up to [MAX_PAGES] pages' worth, its last page may be part full. The fetch limits
 *   ([RECENT_LIMIT], [HIGHLIGHT_LIMIT]) fill at least two pages of the two-row shelves up to a 1600 dp window.
 */
data class HomeLayout(
    /** The page's margins inside its safe sides. */
    val start: Dp,
    val end: Dp,
    /** The lead tile's edge. */
    val heroSize: Dp,
    val wallTile: Dp,
    /** The wall's columns beside the lead tile; later pages have two more. */
    val wallColumns: Int,
    val shelfCover: Dp,
    val shelfColumns: Int,
    val highlightCover: Dp,
    val highlightColumns: Int,
    val playlistColumns: Int,
    val playlistRows: Int,
    val playlistColumnWidth: Dp,
) {
    /** Recently Played tiles on page 1, beside the lead tile. */
    val wallFirstPage: Int get() = wallColumns * WALL_ROWS
    /** Recently Played tiles on every later page: the lead tile's room holds two more columns. */
    val wallPage: Int get() = (wallColumns + 2) * WALL_ROWS
    val highlightPage: Int get() = highlightColumns * HIGHLIGHT_ROWS
    val playlistPage: Int get() = playlistColumns * playlistRows

    /** Recently Played: the lead and the wall beside it on page 1 (item 0 is the lead), [wallPage] on every later page. */
    val recentPaging: ShelfPaging get() = ShelfPaging(1 + wallFirstPage, wallPage)
    /** New in Library: one row a page. */
    val newPaging: ShelfPaging get() = ShelfPaging(shelfColumns, shelfColumns)
    val bestNewPaging: ShelfPaging get() = ShelfPaging(highlightPage, highlightPage)
    val playlistPaging: ShelfPaging get() = ShelfPaging(playlistPage, playlistPage)

    companion object {
        const val WALL_GAP = 12f
        /** Columns are counted at this tile, then the tile grows (or shrinks, under three columns) to fill the block. */
        const val WALL_TILE = 76f
        const val WALL_COLUMNS_MIN = 3
        const val WALL_ROWS = 2
        const val SHELF_GAP = 20f
        const val SHELF_COVER_MAX = 160f
        const val HIGHLIGHT_ROWS = 2
        const val HIGHLIGHT_COVER_MAX = 104f
        const val HIGHLIGHT_COLUMN_GAP = 16f
        const val HIGHLIGHT_ROW_GAP = 12f
        const val HIGHLIGHT_COLUMNS_MIN = 4
        /** A shelf's most pages, so its dots (one a page) are never more than four (wide-layouts §6). */
        const val MAX_PAGES = 4
        /**
         * How many Recently Played albums Home reads (the Mac asks for 40): two full pages beside the lead at every width up
         * to a 1600 dp window (there 1 + 30 + 34), plus the playing album, which leaves the wall. A phone in portrait shows
         * four pages of it (1 + 6 + 3 × 10 = 37).
         */
        const val RECENT_LIMIT = 66
        /**
         * How many Best New albums Home reads from the index (the Mac asks for 32): two full pages of two rows at every width
         * up to a 1600 dp window (2 × 2 × 14 columns); a phone in portrait shows four pages of eight.
         */
        const val HIGHLIGHT_LIMIT = 56
        const val PLAYLIST_TWO_COLUMNS_FROM = 660f
        const val PLAYLIST_COLUMN_GAP = 36f

        /**
         * Home's margins in a window of [shape], beside the [rail] or not: from the window's shape, not the page's width
         * (beside the rail a 600–680 dp phone-landscape page is under 600 and would get 16).
         */
        fun margins(shape: WindowShape, rail: Boolean) = pageMargins(shapeMargin(shape), rail)

        /** The layout for a page [width] wide (the window less its safe sides, the rail's clearance included). */
        fun of(width: Dp, shape: WindowShape, rail: Boolean): HomeLayout {
            val sides = margins(shape, rail)
            val content = max(width.value - sides.start.value - sides.end.value, 200f)
            val (tile, columns) = wall(content)
            val (shelfColumns, shelfCover) = fill(content, SHELF_COVER_MAX, SHELF_GAP, 1)
            val (highlightColumns, highlightCover) = fill(content, HIGHLIGHT_COVER_MAX, HIGHLIGHT_COLUMN_GAP, HIGHLIGHT_COLUMNS_MIN)
            val two = content >= PLAYLIST_TWO_COLUMNS_FROM
            return HomeLayout(sides.start, sides.end, (2 * tile + WALL_GAP).dp, tile.dp, columns,
                shelfCover.dp, shelfColumns, highlightCover.dp, highlightColumns,
                if (two) 2 else 1, if (two) 3 else 4, (if (two) floor((content - PLAYLIST_COLUMN_GAP) / 2) else content).dp)
        }

        /**
         * The wall's tile and columns: n columns beside a lead of `2t + 12` fill the block when
         * `t = (content − 12 n − 12) / (n + 2)`. n is what fits at the 76 tile, so t stays under 94 and needs no cap.
         */
        private fun wall(content: Float): Pair<Float, Int> {
            val columns = max(WALL_COLUMNS_MIN, floor((content - (2 * WALL_TILE + WALL_GAP)) / (WALL_TILE + WALL_GAP)).toInt())
            return floor((content - WALL_GAP * columns - WALL_GAP) / (columns + 2)) to columns
        }

        /** The fewest columns (at least [least]) whose cover is at most [coverMax], the covers filling the row [gap] apart. */
        private fun fill(content: Float, coverMax: Float, gap: Float, least: Int): Pair<Int, Float> {
            val columns = max(least, max(1, ceil((content + gap) / (coverMax + gap)).toInt()))
            return columns to floor((content - gap * (columns - 1)) / columns)
        }
    }
}

/**
 * A paged Home shelf: [first] items on page 1, [size] on every later page. So that no shelf stops on a
 * part-empty page and the two-row shelves are full on every device, a cover shelf (Recently Played, New in Library, Best New) shows whole pages only and at most
 * [HomeLayout.MAX_PAGES] ([shown]); one that does not fill a page shows all it has on one page. Playlists keep a part-full
 * last page ([upToMaxPages]). "Show all" opens the full list.
 */
data class ShelfPaging(val first: Int, val size: Int) {
    /** How many of [available] items a cover shelf shows: whole pages, at most [HomeLayout.MAX_PAGES]; under one page, all. */
    fun shown(available: Int): Int =
        if (available <= first) available
        else first + (min(HomeLayout.MAX_PAGES, 1 + (available - first) / size) - 1) * size

    /** How many of [available] items Playlists shows: all of them up to [HomeLayout.MAX_PAGES] pages' worth. */
    fun upToMaxPages(available: Int): Int = min(available, first + (HomeLayout.MAX_PAGES - 1) * size)

    /** The pages [items] take (none for none). */
    fun pages(items: Int): Int = if (items <= 0) 0 else 1 + (max(0, items - first) + size - 1) / size

    /** The index of [page]'s first item. */
    fun firstItem(page: Int): Int = if (page <= 0) 0 else first + (page - 1) * size

    /** The items on [page]; the range may run past the list's end. */
    fun items(page: Int): IntRange = firstItem(page).let { it until it + if (page <= 0) first else size }

    /** The page holding [lead], never past the last of [pages]. */
    fun pageFor(lead: Int, pages: Int): Int =
        (if (lead < first) 0 else 1 + (lead - first) / size).coerceAtMost(max(0, pages - 1))

    /**
     * The page to show on [current] of [pages] after the page sizes changed (a rotate, a fold or unfold), [lead] being the
     * item that led the page shown before: [current] while it still holds [lead] (a rotate there and back returns to the
     * same page) or while the shelf is empty (loading, after process death: the saved page waits for the items); else the
     * page holding [lead], never past the last.
     */
    fun pageAfterChange(lead: Int, current: Int, pages: Int): Int = when {
        pages <= 0 -> current
        current < pages && lead in items(current) -> current
        else -> pageFor(lead, pages)
    }

    /**
     * The lead after [page] of [pages] settled: [lead] while it is on that page, or past the end of the last one (this layout
     * shows fewer items), so going back to the earlier layout finds it again; else the page's first item.
     */
    fun leadOn(lead: Int, page: Int, pages: Int): Int =
        if (lead in items(page) || (page == pages - 1 && lead > items(page).last)) lead else firstItem(page)
}
