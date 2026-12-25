package io.github.segno_app.android.ui.library

import io.github.segno_app.android.ui.home.HomeList
import io.github.segno_app.core.model.AlbumListType
import org.junit.Assert.*
import org.junit.Test

class AlbumSortTest {
    /** Only the Mac's sorts (`AlbumCollectionKind`), in its pill order; Most Played, Top Rated and Random are gone. */
    @Test fun selectorUsesServerSemanticsAndMacLabels() {
        assertEquals(listOf("Recently Added", "Recent Releases", "Best New", "Recently Played", "Title"), AlbumSort.entries.map { it.label })
        assertEquals("Best New has no list type (the index reads it by releaseKey)", listOf(AlbumListType.NEWEST,
            AlbumListType.RECENT_RELEASES, null, AlbumListType.RECENTLY_PLAYED, AlbumListType.ALPHABETICAL), AlbumSort.entries.map { it.type })
        assertEquals(listOf("Recently Played", "New in Library", "Best New", "Playlists"), HomeList.entries.map { it.title })
    }

    @Test fun theDefaultIsTheMacsAndARetiredSortReadsAsIt() {
        assertEquals(AlbumSort.ADDED, AlbumSort.DEFAULT)
        for (name in listOf("FREQUENT", "RANDOM", "RETIRED", null)) assertEquals("$name", AlbumSort.ADDED, AlbumSort.named(name))
        AlbumSort.entries.forEach { assertEquals(it, AlbumSort.named(it.name)) }
    }
}
