package io.github.segno_app.core.library

import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.ArtistReference
import io.github.segno_app.core.model.Artist
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class LibraryIndexTest {
    private fun artist(name: String) = Artist("id-$name", name, 1)

    @Test fun sectionLettersFoldDiacriticsAndSpecialLetters() {
        assertEquals('E', sectionLetter("Élodie Marchetti"))
        assertEquals('O', sectionLetter("Øst"))
        assertEquals('A', sectionLetter("Ægir"))
        assertEquals('O', sectionLetter("Œuvre"))
        assertEquals('S', sectionLetter("ßeta"))
        assertEquals('T', sectionLetter("Þór"))
        assertEquals('L', sectionLetter("Łukasz"))
        assertEquals('#', sectionLetter("2 Minute Lanterns"))
        assertEquals('#', sectionLetter("+Vessel+"))
        assertEquals('#', sectionLetter("日本"))
        assertEquals('#', sectionLetter(""))
    }

    @Test fun ignoredArticlesMoveArtistsToTheirSortLetter() {
        assertEquals("Velvet Orchard", artistSortKey("The Velvet Orchard", listOf("The", "El", "La")))
        assertEquals("Theremin Club", artistSortKey("Theremin Club", listOf("The")))
        assertEquals("The", artistSortKey("The", listOf("The")))
    }

    @Test fun filterIsCaseAndDiacriticInsensitiveWithOriginalRanges() {
        val list = listOf(artist("Ada Marrow"), artist("Élodie Marchetti"), artist("Omar Haddad"), artist("Bjørk"), artist("Nobody"))
        val result = ArtistFilter.matches(list, " MAR ")
        assertEquals(listOf("Ada Marrow", "Élodie Marchetti", "Omar Haddad"), result.map { it.artist.name })
        assertEquals(4..6, result[0].range); assertEquals(1..3, result[2].range)
        assertEquals(listOf("Élodie Marchetti"), ArtistFilter.matches(list, "elod").map { it.artist.name })
        assertEquals(listOf("Bjørk"), ArtistFilter.matches(list, "BJORK").map { it.artist.name })
        assertEquals(5, ArtistFilter.matches(list, "  ").size)
    }

    @Test fun recentArtistsDeduplicateSkipCompilationsAndLimit() {
        val library = listOf(Artist("a", "Ada", 3, coverArt = "ar-a"))
        val albums = listOf(
            Album("1", "One", artist = "Ada", artistId = "a"),
            Album("2", "Two", artist = "Various Artists", artistId = "va"),
            Album("3", "Three", artist = "Ada", artistId = "a"),
            Album("4", "Comp", artist = "Mix", artistId = "m", isCompilation = true),
            Album("5", "Five", artist = "Bo", artists = listOf(ArtistReference("b", "Bo"))),
            Album("6", "Six")) + (0 until 20).map { Album("x$it", "X", artist = "Z$it", artistId = "z$it") }
        val faces = recentArtists(albums, library)
        assertEquals(listOf("a", "b") + (0 until 8).map { "z$it" }, faces.map { it.id })
        assertEquals("ar-a", faces[0].coverArt); assertEquals("Bo", faces[1].name)
    }

    private val now = ZonedDateTime.of(2026, 10, 22, 15, 0, 0, 0, ZoneId.of("Europe/Zurich")) // a Thursday

    private fun filler(n: Int, make: (Int) -> Album) = (0 until n).map(make)

    @Test fun noSectionsBelowSixtyAlbumsAndTitleTakesTheIndexLetterRuns() {
        val albums = filler(59) { Album("$it", "A$it") }
        val letters = listOf(LibrarySection("#", 1, 0), LibrarySection("A", 59, 1))
        assertTrue(AlbumSectioner.sections(AlbumSectionKind.TITLE, albums, letters, now).isEmpty())
        assertEquals(letters, AlbumSectioner.sections(AlbumSectionKind.TITLE, albums + Album("x", "Ax"), letters, now))
        assertTrue(AlbumSectioner.sections(AlbumSectionKind.RELEASED, albums, emptyList(), now).isEmpty())
    }

    /** The one run-length grouping (the index's letter runs, playlists, the date sections): labels, counts and starts. */
    @Test fun sectionsAreRunsOfEqualLabelsInListOrder() {
        assertEquals(emptyList<LibrarySection>(), emptyList<String>().toLibrarySections())
        assertEquals(listOf(LibrarySection("A", 1, 0)), listOf("A").toLibrarySections())
        assertEquals(listOf(LibrarySection("#", 2, 0), LibrarySection("A", 1, 2), LibrarySection("B", 3, 3), LibrarySection("A", 1, 6)),
            listOf("#", "#", "A", "B", "B", "B", "A").toLibrarySections())
    }

    @Test fun recentlyAddedSections() {
        val dates = listOf("2026-10-20T08:00:00Z", "2026-10-19T00:30:00+02:00", "2026-10-03T10:00:00Z",
            "2026-09-30T10:00:00Z", "2026-01-02T10:00:00Z", "2025-12-31T10:00:00Z", "2019-05-05T10:00:00Z", null)
        val albums = dates.mapIndexed { i, d -> Album("d$i", "D$i", created = d) }
        val padded = albums + filler(60) { Album("old$it", "Old", created = "2018-01-01T00:00:00Z") }
        val sections = AlbumSectioner.sections(AlbumSectionKind.ADDED, padded, emptyList(), now, Locale.ENGLISH)
        assertEquals(listOf("This week", "Earlier in October", "September", "January", "2025", "2019", "Unknown date", "2018"),
            sections.map { it.label })
        assertEquals(listOf(2, 1, 1, 1, 1, 1, 1, 60), sections.map { it.count })
    }

    @Test fun recentlyPlayedAddsTodayAndYesterday() {
        val albums = listOf("2026-10-22T09:00:00Z", "2026-10-21T09:00:00Z", "2026-10-19T09:00:00Z", "2026-10-02T09:00:00Z", "2026-08-01T09:00:00Z")
            .mapIndexed { i, d -> Album("p$i", "P", played = d) } + filler(60) { Album("q$it", "Q", played = "2024-03-01T00:00:00Z") }
        assertEquals(listOf("Today", "Yesterday", "This week", "Earlier in October", "August", "2024"),
            AlbumSectioner.sections(AlbumSectionKind.PLAYED, albums, emptyList(), now, Locale.ENGLISH).map { it.label })
    }

    @Test fun recentReleasesHaveEveryYearThenUndatedLikeTheMac() {
        val years = listOf(2026, 2025, 2017, 2016, 1999, 1994, 1987, null)
        val albums = years.mapIndexed { i, y -> Album("r$i", "R", year = y) } + filler(60) { Album("u$it", "U") }
        assertEquals(listOf("2026", "2025", "2017", "2016", "1999", "1994", "1987", "Undated"),
            AlbumSectioner.sections(AlbumSectionKind.RELEASED, albums, emptyList(), now).map { it.label })
    }

    @Test fun bestNewHasEveryYearThenUndatedLikeTheMac() {
        val years = listOf(2026, 2017, 2016, 1999, 1987, null)
        val albums = years.mapIndexed { i, y -> Album("h$i", "H", year = y) } + filler(60) { Album("u$it", "U") }
        assertEquals(listOf("2026", "2017", "2016", "1999", "1987", "Undated"),
            AlbumSectioner.sections(AlbumSectionKind.HIGHLIGHTS, albums, emptyList(), now).map { it.label })
    }

    @Test fun filterMatchesDecomposedAccentsAndMapsBackToTheOriginalName() {
        val decomposed = "E\u0301lodie Marchetti"
        val list = listOf(Artist("1", decomposed), Artist("2", "Bjork"))
        val match = ArtistFilter.matches(list, "elodie").single()
        assertEquals(decomposed, match.artist.name)
        assertEquals(0..6, match.range)
        assertEquals(listOf("1"), ArtistFilter.Index(list).matches("MAR").map { it.artist.id })
    }
}
