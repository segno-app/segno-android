package io.github.segno_app.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

/** The artist sheet plays the releases in the server's (chronological, §5.2) order. */
class ArtistPlayOrderTest {
    @Test fun playAndAddToQueueGoInTheServersOrder() {
        fun album(id: String, year: Int?) = Album(id, id, year = year, artistId = "a")
        val projection = ArtistProjection.ordered(listOf(album("old", 1999), album("mid", 2005), album("new", 2020), album("undated", null)), emptyList())
        assertEquals(listOf("old", "mid", "new", "undated"), projection.playOrder.map { it.id })
        assertEquals("new", projection.newestRelease?.id)
    }
}
