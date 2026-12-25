package io.github.segno_app.android.ui.library

import io.github.segno_app.core.library.AlbumSectionKind
import io.github.segno_app.core.library.LibrarySection
import io.github.segno_app.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** Albums tab paging and sections, pinned sections and the discography indices. */
@OptIn(ExperimentalCoroutinesApi::class)
class Ds9LibraryTest {
    // The index's reads and their letter runs are tested in :core (IndexReaderTest).
    private fun items(vararg rows: Triple<Int, Int, Int>) = rows.map { (index, top, size) -> VisibleItem(index, top, size, null) }

    @Test fun pinnedSectionAndPushUp() {
        val headers = intArrayOf(2, 10, 20)
        // At the top: the first header is still below the line.
        assertEquals(-1, pinnedSection(headers, items(Triple(0, 0, 100), Triple(1, 100, 50), Triple(2, 150, 40)), 60f))
        // Header 0 has scrolled under the line.
        val scrolled = items(Triple(2, 50, 40), Triple(3, 90, 200), Triple(10, 290, 40))
        assertEquals(0, pinnedSection(headers, scrolled, 60f))
        assertEquals(0f, pinnedPush(headers, scrolled, 0, 60f, 40f))
        // The next header approaches: the pinned one moves up with it.
        val pushing = items(Triple(9, -100, 180), Triple(10, 80, 40), Triple(11, 120, 200))
        assertEquals(0, pinnedSection(headers, pushing, 60f))
        assertEquals(-20f, pinnedPush(headers, pushing, 0, 60f, 40f))
        // At the list's top the first header itself spans the line but has not reached it: nothing pinned.
        assertEquals(-1, pinnedSection(headers, items(Triple(2, 64, 40), Triple(3, 104, 200)), 60f))
        // Exactly at the line, the next section takes over.
        assertEquals(1, pinnedSection(headers, items(Triple(10, 60, 40), Triple(11, 100, 200)), 60f))
    }

    @Test fun sectionIndexAndInitials() {
        assertEquals("ET", initials("Ekström & the Long Name"))
        assertEquals("H", initials("halden"))
        val sections = listOf(LibrarySection("#", 2, 0), LibrarySection("A", 1, 2), LibrarySection("B", 1, 3), LibrarySection("E", 2, 4))
        assertEquals(3, io.github.segno_app.core.library.ArtistIndex.ordered(emptyList(), sections).sectionOf(5))
    }
}
