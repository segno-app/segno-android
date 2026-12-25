package io.github.segno_app.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

/** The discography by Segno's release type, Albums first; empty sections left out. */
class DiscographySectionsTest {
    private fun album(id: String, year: Int, vararg types: String) =
        Album(id, id, "Artist", year = year, releaseTypes = types.toList().ifEmpty { null })

    @Test fun groupsByReleaseTypeInTheSortOrder() {
        val own = listOf(album("a1", 2001, "album"), album("s1", 2002, "Single"), album("e1", 2003, "EP"),
            album("l1", 2004, "live"), album("a2", 2005), album("x1", 2006, "soundtrack"))
        val p = ArtistProjection.ordered(own, emptyList())
        assertEquals(listOf("Albums" to listOf("a1", "a2", "x1"), "EPs" to listOf("e1"), "Singles" to listOf("s1"), "Live" to listOf("l1")),
            p.sections(false).map { it.title to it.layout.albums.map(Album::id) })
        assertEquals(listOf("x1", "a2", "a1"), p.sections(true).first().layout.albums.map(Album::id))
    }
}
