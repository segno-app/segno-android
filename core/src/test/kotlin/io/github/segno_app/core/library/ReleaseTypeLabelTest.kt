package io.github.segno_app.core.library

import org.junit.Assert.*
import org.junit.Test

class ReleaseTypeLabelTest {
    @Test fun knownTypesGetTheirUsualSpelling() {
        for ((raw, want) in listOf("album" to "Album", "ALBUM" to "Album", "ep" to "EP", "Ep" to "EP", "single" to "Single",
            "compilation" to "Compilation", "live" to "Live", "soundtrack" to "Soundtrack", "djmix" to "DJ mix", "spokenword" to "Spoken word"))
            assertEquals(raw, want, ReleaseTypeLabel.label(raw))
    }
    @Test fun unknownTypeGetsACapitalLetterAndKeepsTheRest() {
        assertEquals("Field recording", ReleaseTypeLabel.label("field recording"))
        assertEquals("MiniAlbum", ReleaseTypeLabel.label("miniAlbum"))
    }
    @Test fun blankIsNoLabel() { assertNull(ReleaseTypeLabel.label("  ")); assertNull(ReleaseTypeLabel.label(null)) }
    @Test fun ofTakesTheFirstUsableTypeOrAlbum() {
        assertEquals("Album", ReleaseTypeLabel.of(null))
        assertEquals("Album", ReleaseTypeLabel.of(emptyList()))
        assertEquals("Album", ReleaseTypeLabel.of(listOf("album", "live")))
        assertEquals("EP", ReleaseTypeLabel.of(listOf("", "ep")))
    }

    /**
     * The Mac's table (the Mac app's `NowPlayingPageTests.upNextReleaseWord`), then its `DiscographyOrderTests` rank
     * cases through `kindWord(of:)` (rank 0/1/2 is the plain word, else `kindLabel`, else the header's "Album").
     */
    @Test fun kindWordFollowsTheMacRule() {
        val table = listOf(
            listOf("album") to "Album", listOf("ep") to "EP", listOf("single") to "Single", listOf("album", "live") to "Live",
            listOf("album", "compilation") to "Compilation", listOf("album", "soundtrack") to "Soundtrack",
            listOf("album", "anthology") to "Anthology", listOf("EP") to "EP", emptyList<String>() to "Album", listOf("remix") to "Album",
            // DiscographyOrderTests.ranks
            listOf("unknown") to "Album", listOf("soundtrack") to "Soundtrack", listOf("live") to "Live",
            listOf("compilation") to "Compilation", listOf("anthology") to "Anthology",
            // DiscographyOrderTests.secondaryTypes
            listOf("live", "album") to "Live", listOf("ep", "live") to "Live", listOf("single", "soundtrack") to "Soundtrack",
            // DiscographyOrderTests.plainTypes
            listOf("single", "album") to "Album", listOf("single", "ep") to "EP", listOf(" EP ") to "EP", listOf("Album") to "Album",
        )
        for ((types, word) in table) assertEquals("$types", word, ReleaseTypeLabel.kindWord(types))
        assertEquals("no types at all", "Album", ReleaseTypeLabel.kindWord(null))
    }
}
