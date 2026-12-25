package io.github.segno_app.android.ui.library

import io.github.segno_app.android.ui.common.WindowShape
import io.github.segno_app.android.ui.offline.sectionedIndex
import io.github.segno_app.core.library.LibrarySection
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** wide-layouts §6: Artists rows in columns, full-span letter headers, and the pinned letter / scroller bubble mapping. */
class ArtistColumnsTest {
    @Test fun columnsByWindowShapeAndFontScale() {
        assertEquals(1, artistColumns(WindowShape.PhonePortrait, 1f))
        assertEquals(1, artistColumns(WindowShape.PhonePortrait, 2f))
        assertEquals(2, artistColumns(WindowShape.PhoneLandscape, 1f))
        assertEquals(2, artistColumns(WindowShape.TabletPortrait, 1f))
        assertEquals(3, artistColumns(WindowShape.TabletLandscape, 1f))
        assertEquals(3, artistColumns(WindowShape.TabletLandscape, 1.3f))
        assertEquals(2, artistColumns(WindowShape.TabletLandscape, 1.5f))
        assertEquals(2, artistColumns(WindowShape.TabletLandscape, 2f))
    }

    // "#" 2 artists, "A" 3, "B" 1, "E" 4; after the filter and Recently played (lead 2).
    private val sections = listOf(LibrarySection("#", 2, 0), LibrarySection("A", 3, 2), LibrarySection("B", 1, 5), LibrarySection("E", 4, 6))

    @Test fun gutterStartsAreEachSectionsFirstRow() {
        assertArrayEquals(intArrayOf(2, 4, 7, 8), artistSectionStarts(sections, lead = 2, headers = false))
    }

    @Test fun headerStartsSitJustBeforeTheirFirstArtist() {
        val starts = artistSectionStarts(sections, lead = 2, headers = true)
        assertArrayEquals(intArrayOf(2, 5, 9, 11), starts)
        // The grid index of each section's first artist (as the anchored state and the rows use it) follows its header.
        sections.forEachIndexed { s, section -> assertEquals(starts[s] + 1, sectionedIndex(section.start, 2, sections)) }
        // The last artist is the last item: 2 lead + 10 artists + 4 headers.
        assertEquals(15, sectionedIndex(9, 2, sections))
    }

    @Test fun pinnedLetterInTwoColumnsLandsOnTheRightHeader() {
        val starts = artistSectionStarts(sections, lead = 2, headers = true)
        fun item(index: Int, top: Int, size: Int) = VisibleItem(index, top, size, null)
        // Grid rows of two: "A" header (5) has scrolled under the line; its rows 6|7 then 8 share tops; "B" header (9) below.
        val scrolled = listOf(item(5, 20, 40), item(6, 60, 64), item(7, 60, 64), item(8, 124, 64), item(9, 188, 40), item(10, 228, 64))
        assertEquals(1, pinnedSection(starts, scrolled, 70f))
        // "B" header reaches the line: "B" takes over, though its single row shares no line with "E".
        val next = listOf(item(8, -4, 64), item(9, 60, 40), item(10, 100, 64), item(11, 164, 40), item(12, 204, 64), item(13, 204, 64))
        assertEquals(2, pinnedSection(starts, next, 60f))
        // "E" approaches: the pinned "B" is pushed up by it.
        assertEquals(-4f, pinnedPush(starts, next, 2, 60f, 108f))
    }

    @Test fun aLetterHeaderAtTheTopMapsToItsFirstArtistWhenHeadersGo() {
        // Columns → one column with "A" (section 1) at the top: after the filter and Recently played and "#"'s two rows: index 4, not 5.
        assertEquals(4, letterHeaderRow(letterKey(1, "A"), sections, lead = 2))
        assertEquals(8, letterHeaderRow(letterKey(3, "E"), sections, lead = 2))
        // A label with a dash still parses by its section number.
        assertEquals(2, letterHeaderRow(letterKey(0, "#-x"), sections, lead = 2))
        // Not a header (an artist id, the filter) or a section that no longer exists: Compose's own key restore applies.
        assertEquals(null, letterHeaderRow("artist-7", sections, lead = 2))
        assertEquals(null, letterHeaderRow("filter", sections, lead = 2))
        assertEquals(null, letterHeaderRow(letterKey(9, "Z"), sections, lead = 2))
    }
}
