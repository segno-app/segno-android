package io.github.segno_app.android.ui.player

import io.github.segno_app.core.model.Album
import io.github.segno_app.core.playback.QueueEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Landscape Now Playing's Up Next: the playing run only and its header, as the Mac's `UpNextRows` (the Mac app's
 * `NowPlayingPageTests`: `upNextAlbum`, `upNextLoose`, `upNextHeaderKind`, `upNextPlaylistName`).
 */
class UpNextRunTest {
    private fun album(id: String, n: Int, minutes: Long = 5, year: Int? = null) =
        List(n) { QueueEntry("$id$it", albumId = id, album = "Album $id", durationMs = minutes * 60_000, year = year, trackNumber = it + 1) }
    private fun single(id: String) = QueueEntry(id, albumId = "single-$id", album = "Single $id", durationMs = 4 * 60_000)

    /** The playing album's tile as the index gives it: [types], [count] songs, [seconds] long. */
    private fun tile(id: String, types: List<String>? = null, count: Int? = null, seconds: Int? = null, year: Int? = null) =
        Album(id, "Album $id", releaseTypes = types, songCount = count, duration = seconds, year = year)
    private fun types(vararg t: String) = tile("p", t.toList(), year = 1998)
    /** The run's facts without a year: its count and length. */
    private fun UpNextRun.facts(count: String) = header(start, null).copy(year = null).factLines(count).first()
    private fun UpNextRun.spokenFacts(count: String) = header(start, null).copy(year = null).spokenFactLines(count).first().second

    private val queue = album("a", 3) + single("x") + single("y") + album("b", 9) + single("z")

    @Test fun anAlbumRunIsItsBlock() {
        val run = upNextRun(queue, current = 7)!!
        assertEquals(5, run.start)
        assertEquals(9, run.entries.size)
        assertFalse(run.loose)
        // The album's name moved to the header's title: the facts are the count and the length.
        assertEquals("9 songs · 45m", run.facts("9 songs"))
    }

    @Test fun consecutiveSinglesMakeOneLooseRun() {
        val run = upNextRun(queue, current = 4)!!
        assertEquals(3, run.start)
        assertEquals(listOf("x", "y"), run.entries.map { it.songId })
        assertTrue(run.loose)
        assertEquals("2 songs · 8m", run.facts("2 songs"))
    }

    @Test fun noCurrentFallsBackToTheFirstRunAndAnEmptyQueueHasNone() {
        assertEquals(0, upNextRun(queue, current = -1)!!.start)
        assertNull(upNextRun(emptyList(), current = 0))
    }

    @Test fun anHourLongRunReadsInHoursAndAnUnknownLengthIsLeftOut() {
        assertEquals("12 songs · 1h 12m", upNextRun(album("c", 12, 6), 0)!!.facts("12 songs"))
        assertEquals("3 songs", upNextRun(album("d", 3, 0), 0)!!.facts("3 songs"))
    }

    /** TalkBack hears each facts line with the length spelled out, the same number. */
    @Test fun theFactsLinesSpokenForTalkBack() {
        assertEquals("12 songs, 1 hour 12 minutes", upNextRun(album("c", 12, 6), 0)!!.spokenFacts("12 songs"))
        assertEquals("3 songs", upNextRun(album("d", 3, 0), 0)!!.spokenFacts("3 songs"))
        val run = upNextRun(pressStart, current = 0)!!
        assertEquals(listOf("1998 · 12 songs · 1h 0m" to "1998, 12 songs, 1 hour 0 minutes", "12 songs · 1h 0m" to "12 songs, 1 hour 0 minutes",
            "12 songs" to "12 songs"), run.header(0, types("album")).spokenFactLines("12 songs"))
        val unknown = upNextRun(album("d", 3, 0), 0)!!
        assertEquals(listOf("3 songs" to "3 songs"), unknown.header(0, null).spokenFactLines("3 songs"))
    }

    // ---- the header (Mac `upNextHeaderKind`) ----

    /** The songs carry another year than the album: the header shows the album's. */
    private val pressStart = album("p", 12, year = 2004).map { it.copy(album = "Press Start") }

    @Test fun anAlbumRunIsItsReleaseWithItsKindNameAndYear() {
        val run = upNextRun(pressStart, current = 3)!!
        val header = run.header(3, album = types("album"))
        assertEquals(UpNextHeader(UpNextHeader.Kind.Release, "Album", "Press Start", 1998, albumId = "p", lengthMs = 60 * 60_000), header)
        assertEquals("Album, Press Start", header.heading)
        // With no room the year goes first, then the length; the count never.
        assertEquals(listOf("1998 · 12 songs · 1h 0m", "12 songs · 1h 0m", "12 songs"), header.factLines("12 songs"))
    }

    /** The header crossfades on its run; the release word arriving from the index (Album → EP) fades alone. */
    @Test fun theReleaseWordIsNotPartOfTheRunsKey() {
        val run = upNextRun(pressStart, current = 0)!!
        assertEquals(run.header(0, null).runKey, run.header(0, types("ep")).runKey)
        assertNotEquals(run.header(0, null).runKey, upNextRun(album("q", 2), 0)!!.header(0, null).runKey)
    }

    @Test fun anEpAndALiveAlbumTakeTheirOwnWord() {
        val run = upNextRun(pressStart, current = 0)!!
        assertEquals("EP", run.header(0, types("ep")).word)
        val live = run.header(0, types("album", "live"))
        assertEquals("Live", live.word)
        assertEquals("Live, Press Start", live.heading)
    }

    @Test fun anAlbumWhoseTypesAreNotKnownIsAnAlbum() {
        val run = upNextRun(pressStart, current = 0)!!
        assertEquals("Album", run.header(0, null).word)
        // An album without a year: no year in the facts.
        val undated = upNextRun(album("u", 2), 0)!!.header(0, null)
        assertEquals(listOf("2 songs · 10m", "2 songs"), undated.factLines("2 songs"))
    }

    /** A playlist's queue is the playlist, whole: one loose run of all its songs, whatever album runs it holds. */
    @Test fun aPlaylistsQueueIsThePlaylistWhole() {
        val setlist = listOf(single("x")) + album("b", 3) + single("y") + album("c", 4)
        val run = upNextRun(setlist, current = 2, playlist = "Setlist")!!
        assertEquals(0, run.start)
        assertEquals(setlist, run.entries)
        assertTrue(run.loose)
        // Its length is its songs', never the playing album's own, even with that album's tile at hand.
        val header = run.header(2, tile("b", listOf("album"), count = 3, seconds = 60, year = 1998))
        assertEquals(UpNextHeader(UpNextHeader.Kind.Playlist, "Playlist", "Setlist", lengthMs = 43 * 60_000), header)
        assertEquals("Playlist, Setlist", header.heading)
        assertEquals(listOf("9 songs · 43m", "9 songs"), header.factLines("9 songs"))
        assertFalse("a playlist's songs rate no album", showsAlbumStars(run))
        assertNull(upNextRun(emptyList(), 0, playlist = "Setlist"))
        // A playlist of one whole album's songs is still the playlist: its length is its songs', never the tile's.
        val whole = upNextRun(album("b", 3), current = 0, playlist = "Setlist")!!
        assertTrue(whole.loose)
        assertEquals(UpNextHeader(UpNextHeader.Kind.Playlist, "Playlist", "Setlist", lengthMs = 15 * 60_000),
            whole.header(0, tile("b", listOf("album"), count = 3, seconds = 18 * 60, year = 2001)))
    }

    /** A playlist's run draws its songs only: no disc heading, even for a two-disc album's songs in it. */
    @Test fun aPlaylistShowsNoDiscHeadings() {
        val twoDiscs = List(4) { QueueEntry("d$it", albumId = "d", discNumber = 1 + it / 2, trackNumber = 1 + it % 2) }
        assertEquals(List(4) { null }, upNextCells(upNextRun(twoDiscs, 0, playlist = "Two discs")!!).map { it.disc })
        assertEquals(listOf(1, null, null, 2, null, null), upNextCells(upNextRun(twoDiscs, 0)!!).map { it.disc })
    }

    /** Only `playlistId` makes a playlist: a named queue of single songs is Up next, a blank name none. */
    @Test fun upNextPlaylistNameNeedsThePlaylistId() {
        val loaded = io.github.segno_app.core.queues.SegnoQueue("q1", name = "  Road Trip\n", playlistId = "pl1", version = 1)
        assertEquals("Road Trip", upNextPlaylistName(loaded))
        assertNull(upNextPlaylistName(loaded.copy(playlistId = null)))
        assertNull(upNextPlaylistName(loaded.copy(playlistId = "")))
        assertNull(upNextPlaylistName(loaded.copy(name = " ")))
        assertNull(upNextPlaylistName(null))
        assertEquals(UpNextHeader.Kind.UpNext, upNextRun(List(4) { single("p$it") }, current = 0)!!.header(0, null).kind)
    }

    @Test fun aLooseRunInAMixedQueueIsUpNextAndItsAlbumsAreReleases() {
        val mixed = album("a", 3) + single("x") + single("y") + album("b", 3)
        assertEquals(UpNextHeader.Kind.UpNext, upNextRun(mixed, 3)!!.header(3, null).kind)
        assertEquals(UpNextHeader(UpNextHeader.Kind.Release, "Single", "Album a", albumId = "a", lengthMs = 15 * 60_000), upNextRun(mixed, 0)!!.header(0, tile("a", listOf("single"))))
    }

    /** The whole album reads Segno's album length (as the album page); a part adds its songs up once. */
    @Test fun theWholeAlbumReadsItsOwnLengthAndAPartAddsUpExactly() {
        val songs = List(3) { QueueEntry("w$it", albumId = "w", album = "W", durationMs = 89_700, trackNumber = it + 1) }   // 4:29.1 together
        val run = upNextRun(songs, 0)!!
        assertEquals("3 songs · 4m", run.facts("3 songs"))
        assertEquals("3 songs · 5m", run.header(0, tile("w", count = 3, seconds = 270)).factLines("3 songs").first())
        assertEquals("a part of the album adds its songs up", "3 songs · 4m", run.header(0, tile("w", count = 12, seconds = 3600)).factLines("3 songs").first())
        val repeated = upNextRun(songs.take(2) + songs[0].copy(id = java.util.UUID.randomUUID(), trackNumber = 3), 0)!!
        assertFalse(repeated.loose)
        assertEquals("a song twice is not the whole album", "3 songs · 4m", repeated.header(0, tile("w", count = 3, seconds = 270)).factLines("3 songs").first())
        assertEquals("another album's tile is not used", "3 songs · 4m", run.header(0, tile("x", count = 3, seconds = 270)).factLines("3 songs").first())
    }

    /** The album's tile arriving from the index changes the length in place: no crossfade. */
    @Test fun theAlbumsLengthIsNotPartOfTheRunsKey() {
        val run = upNextRun(album("w", 3), 0)!!
        assertEquals(run.header(0, null).runKey, run.header(0, tile("w", count = 3, seconds = 3600)).runKey)
    }

    /** Never the song's year: none until the album's tile answers, none for an album without one or another album's tile. */
    @Test fun theHeadersYearIsTheAlbumsOnly() {
        val run = upNextRun(pressStart, current = 0)!!
        assertNull(run.header(0, null).year)
        assertNull(run.header(0, tile("p")).year)
        assertNull(run.header(0, tile("q", year = 1977)).year)
        assertEquals(1998, run.header(0, tile("p", year = 1998)).year)
    }

    /** The list opens on the row above the playing one, or on the disc heading above that (DISC 1 shows at the top). */
    @Test fun theListOpensOnTheDiscHeadingAboveTheFirstSongs() {
        val entries = List(4) { QueueEntry("d$it", albumId = "d", discNumber = 1 + it / 2, trackNumber = 1 + it % 2) }
        val cells = upNextCells(upNextRun(entries, 0)!!)
        assertEquals(listOf(1, null, null, 2, null, null), cells.map { it.disc })
        assertEquals(0, upNextScrollTarget(cells, 1, 1))   // disc 1's first song
        assertEquals(0, upNextScrollTarget(cells, 2, 1))   // its second: the heading above the row above
        assertEquals(3, upNextScrollTarget(cells, 4, 1))   // disc 2's first song: its heading
        assertEquals(3, upNextScrollTarget(cells, 5, 1))   // its second: the heading again
        // As the Mac: a third of the rows that fit above the playing one.
        assertEquals(2, upNextScrollTarget(cells, 5, 3))   // disc 1's last song, above disc 2's heading
        assertEquals(0, upNextScrollTarget(cells, 2, 5))   // never above the first
    }

    /** The end stops on a whole row: the padding is what the last whole items leave of the height. */
    @Test fun theEndStopsOnAWholeRow() {
        assertEquals(4f, upNextEndPadding(listOf(48f, 48f, 48f), available = 100f))
        assertEquals(1f, upNextEndPadding(listOf(30f, 51f, 48f), available = 100f))
        assertEquals(30f, upNextEndPadding(listOf(40f, 30f), available = 100f))   // all fit: no scroll
    }

    /** Single songs (a playlist's, hand-queued) show no album stars; an album's run does. */
    @Test fun albumStarsOnlyInAnAlbumsRun() {
        val mixed = album("a", 3) + single("x") + single("y")
        assertTrue(showsAlbumStars(upNextRun(mixed, 1)))
        assertFalse(showsAlbumStars(upNextRun(mixed, 3)))
        assertFalse("a lone hand-queued song", showsAlbumStars(upNextRun(album("a", 3) + single("x") + album("b", 2), 3)))
        assertFalse(showsAlbumStars(null))
    }
}
