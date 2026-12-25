package io.github.segno_app.core.library

import io.github.segno_app.core.model.Playlist
import java.time.Instant
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistOrderTest {
    private val now = Instant.parse("2026-10-26T12:00:00Z")
    private val us = Locale.US
    private fun playlist(id: String, name: String = id, tracks: Int? = 10, seconds: Int? = 600, changed: String? = null, created: String? = null) =
        Playlist(id, name, songCount = tracks, duration = seconds, changed = changed, created = created)
    private fun ids(sort: PlaylistSort, list: List<Playlist>) = PlaylistOrder.sort(sort, list, us).map { it.id }

    @Test fun labelsAreTheApprovedOnes() {
        assertEquals(listOf("Name", "Recently changed", "Recently created", "Most songs", "Longest"), PlaylistSort.entries.map { it.label })
        assertEquals(PlaylistSort.NAME, PlaylistSort.entries.first())
    }

    @Test fun nameSortIsAToZWithHashFirstAndLeadingArticlesIgnored() {
        val list = listOf(playlist("c", "Charlie"), playlist("the", "The Bravo"), playlist("n", "99 Problems"),
            playlist("a", "alpha"), playlist("e", "Édith"))
        assertEquals(listOf("n", "a", "the", "c", "e"), ids(PlaylistSort.NAME, list))
    }

    /** Names sort as Segno sends them; a "[Auto]" prefix is no tag any more. */
    @Test fun bracketedNamesSortAsTheyAre() {
        val list = listOf(playlist("z", "Zen"), playlist("a", "[Auto] Recently Added"), playlist("b", "Bravo"))
        assertEquals(listOf("a", "b", "z"), ids(PlaylistSort.NAME, list))
    }

    @Test fun changedAndCreatedAreNewestFirstAndUndatedLast() {
        val list = listOf(
            playlist("old", changed = "2025-01-01T00:00:00Z", created = "2026-01-01T00:00:00Z"),
            playlist("new", changed = "2026-10-01T10:00:00.123456789Z", created = "2024-01-01T00:00:00Z"),
            playlist("none"),
            playlist("mid", changed = "2026-03-01T00:00:00+02:00", created = "2025-06-01T00:00:00Z"))
        assertEquals(listOf("new", "mid", "old", "none"), ids(PlaylistSort.CHANGED, list))
        assertEquals(listOf("old", "mid", "new", "none"), ids(PlaylistSort.CREATED, list))
    }

    @Test fun tracksAndLongestAreDescendingAndTiesFallBackToName() {
        val list = listOf(playlist("b", "Beta", tracks = 5, seconds = 100), playlist("a", "Alpha", tracks = 5, seconds = 300),
            playlist("big", "Zed", tracks = 50, seconds = 200), playlist("nil", "Nil", tracks = null, seconds = null))
        assertEquals(listOf("big", "a", "b", "nil"), ids(PlaylistSort.TRACKS, list))
        assertEquals(listOf("a", "big", "b", "nil"), ids(PlaylistSort.LONGEST, list))
    }

    @Test fun letterSectionsOnlyForNameAndOnlyFromTheAlbumThreshold() {
        val many = (0 until AlbumSectionThreshold).map { playlist("p$it", (if (it < 40) "Apple " else "Berry ") + it) }
        val sorted = PlaylistOrder.sort(PlaylistSort.NAME, many, us)
        assertEquals(listOf(LibrarySection("A", 40, 0), LibrarySection("B", 20, 40)), PlaylistOrder.sections(PlaylistSort.NAME, sorted))
        assertTrue(PlaylistOrder.sections(PlaylistSort.CHANGED, sorted).isEmpty())
        assertTrue(PlaylistOrder.sections(PlaylistSort.NAME, sorted.drop(1)).isEmpty())
    }

    @Test fun tracksArePluralised() {
        assertEquals("0 songs", PlaylistOrder.songs(0, us))
        assertEquals("1 song", PlaylistOrder.songs(1, us))
        assertEquals("24 songs", PlaylistOrder.songs(24, us))
        assertEquals("1,204 songs", PlaylistOrder.songs(1204, us))
    }

    @Test fun relativeTime() {
        fun ago(seconds: Long) = PlaylistOrder.relativeTime(now.minusSeconds(seconds), now)
        assertEquals("just now", ago(0)); assertEquals("just now", ago(59)); assertEquals("just now", ago(-3600))
        assertEquals("1 min ago", ago(60)); assertEquals("59 min ago", ago(59 * 60 + 59))
        assertEquals("1 h ago", ago(3600)); assertEquals("23 h ago", ago(23 * 3600 + 3599))
        assertEquals("yesterday", ago(24 * 3600)); assertEquals("yesterday", ago(47 * 3600))
        assertEquals("2 days ago", ago(48 * 3600)); assertEquals("6 days ago", ago(6 * 86400 + 1))
        assertEquals("1 week ago", ago(7 * 86400)); assertEquals("2 weeks ago", ago(14 * 86400)); assertEquals("4 weeks ago", ago(29 * 86400))
        assertEquals("1 month ago", ago(30 * 86400)); assertEquals("11 months ago", ago(364 * 86400))
        assertEquals("1 year ago", ago(365 * 86400)); assertEquals("3 years ago", ago(3 * 365 * 86400 + 86400))
    }

    @Test fun metadataLine() {
        val p = playlist("p", tracks = 24, seconds = 92 * 60, changed = "2026-10-23T12:00:00Z", created = "2026-09-28T12:00:00Z")
        fun line(sort: PlaylistSort, playlist: Playlist = p) = PlaylistOrder.metadata(playlist, sort, now, us)
        assertEquals("24 songs · 1h 32m", line(PlaylistSort.NAME))
        assertEquals("24 songs · 1h 32m", line(PlaylistSort.TRACKS))
        assertEquals("24 songs · 1h 32m", line(PlaylistSort.LONGEST))
        assertEquals("24 songs · 1h 32m · 3 days ago", line(PlaylistSort.CHANGED))
        assertEquals("24 songs · 1h 32m · 4 weeks ago", line(PlaylistSort.CREATED))
        assertEquals("1 song · 3m", line(PlaylistSort.NAME, playlist("one", tracks = 1, seconds = 180)))
        assertEquals("2 songs · 2h 0m", line(PlaylistSort.NAME, playlist("two", tracks = 2, seconds = 7200)))
        assertEquals("0 songs", line(PlaylistSort.NAME, playlist("empty", tracks = null, seconds = null)))
        // Missing or unreadable dates drop only the time part.
        assertEquals("24 songs · 1h 32m", line(PlaylistSort.CHANGED, p.copy(changed = null)))
        assertEquals("24 songs · 1h 32m", line(PlaylistSort.CREATED, p.copy(created = "garbage")))
    }

    /** TalkBack hears the length spelled out, the same number (CollectionLength.spoken). */
    @Test fun spokenMetadataLine() {
        val p = playlist("p", tracks = 24, seconds = 92 * 60, changed = "2026-10-23T12:00:00Z")
        fun spoken(sort: PlaylistSort, playlist: Playlist = p, songs: String? = null) = PlaylistOrder.spokenMetadata(playlist, sort, now, us, songs)
        assertEquals("24 songs, 1 hour 32 minutes", spoken(PlaylistSort.NAME))
        assertEquals("24 songs, 1 hour 32 minutes, 3 days ago", spoken(PlaylistSort.CHANGED))
        assertEquals("1 song, 3 minutes", spoken(PlaylistSort.NAME, playlist("one", tracks = 1, seconds = 180)))
        assertEquals("0 songs", spoken(PlaylistSort.NAME, playlist("empty", tracks = null, seconds = null)))
        assertEquals("21 of 23 songs, 1 hour 32 minutes", spoken(PlaylistSort.NAME, songs = "21 of 23 songs"))
    }
}
