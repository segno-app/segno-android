package io.github.segno_app.core.library

import org.junit.Assert.assertEquals
import org.junit.Test

/** The line under a plain row's title (design spec §10 Rows). */
class ArtistAlbumLineTest {
    @Test fun artistThenAlbumAndBlanksLeftOut() {
        assertEquals("Epica · Omega", artistAlbumLine("Epica", "Omega"))
        assertEquals("Omega", artistAlbumLine(" ", "Omega"))
        assertEquals("Epica", artistAlbumLine("Epica", null))
        assertEquals("", artistAlbumLine(null, ""))
    }
}
