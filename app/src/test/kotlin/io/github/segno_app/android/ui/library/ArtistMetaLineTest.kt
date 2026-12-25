package io.github.segno_app.android.ui.library

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The artist page's meta line "releases · span · genre" ([artistMetaLine]); the genre is Segno's first
 * `genres` entry (pinned at the index in `IndexAccentTest.theArtistPageGenreIsSegnosFirstGenre`). Without a genre there is
 * no genre part and no trailing " · ".
 */
class ArtistMetaLineTest {
    @Test fun aGenreIsTheLastPart() {
        assertEquals("3 releases · 2001–2010 · Jazz", artistMetaLine("3 releases", "2001–2010", "Jazz"))
    }

    @Test fun noGenreLeavesNoGenrePart() {
        assertEquals("3 releases · 2001–2010", artistMetaLine("3 releases", "2001–2010", null))
        assertEquals("3 releases · 2001–2010", artistMetaLine("3 releases", "2001–2010", ""))
        assertEquals("3 releases · 2001–2010", artistMetaLine("3 releases", "2001–2010", "  "))
    }

    @Test fun noSpanKeepsTheGenre() {
        assertEquals("1 release · Jazz", artistMetaLine("1 release", null, "Jazz"))
        assertEquals("1 release", artistMetaLine("1 release", null, null))
    }
}
