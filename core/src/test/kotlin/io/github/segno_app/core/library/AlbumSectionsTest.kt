package io.github.segno_app.core.library

import io.github.segno_app.core.testing.inAlbumOrder
import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.model.*
import org.junit.Assert.*
import org.junit.Test

/** Disc headings, resume progress and the group removal range. */
class AlbumSectionsTest {
    private fun song(id: String, disc: Int?, track: Int, seconds: Int, subtitle: String? = null) =
        Song(id, "T$id", discNumber = disc, track = track, duration = seconds, discSubtitle = subtitle)

    @Test fun singleDiscAlbumHasNoHeading() {
        val rows = AlbumSections.rows(listOf(song("1", null, 1, 60), song("2", 1, 2, 60)))
        assertTrue(rows.all { it is AlbumRow.Track })
        assertEquals(listOf(0, 1), rows.map { (it as AlbumRow.Track).index })
    }

    @Test fun multiDiscAlbumGetsOneHeadingPerDiscWithCountsAndTitle() {
        val songs = listOf(song("1", 1, 1, 300), song("2", 1, 2, 300, "Studio"), song("3", 2, 1, 600), song("4", 2, 2, 540, "Live"))
        val rows = AlbumSections.rows(songs)
        assertEquals(6, rows.size)
        val first = rows[0] as AlbumRow.Disc
        assertEquals("Disc 1", first.name); assertEquals("2 songs · 10m", first.facts)
        assertEquals("Studio", first.title)
        assertEquals(listOf("1", "2"), listOf(rows[1], rows[2]).map { (it as AlbumRow.Track).song.id })
        val second = rows[3] as AlbumRow.Disc
        assertEquals("Disc 2", second.name); assertEquals("2 songs · 19m", second.facts)
        assertEquals("Live", second.title)
        // Track rows keep their index into the full list, so tapping a row plays from the right song.
        assertEquals(listOf(2, 3), listOf(rows[4], rows[5]).map { (it as AlbumRow.Track).index })
        assertEquals(2, AlbumSections.discCount(songs))
    }

    @Test fun singularTrackAndDurationFormatting() {
        val rows = AlbumSections.rows(listOf(song("1", 1, 1, 30), song("2", 2, 1, 30)))
        assertEquals("1 song · 1m", (rows[0] as AlbumRow.Disc).facts)
        assertEquals("1 song · 1h 4m", AlbumRow.Disc(1, null, 1, (64 * 60 + 10) * 1000L).facts)
        assertEquals("a disc without lengths", "3 songs", AlbumRow.Disc(2, null, 3, 0).facts)
    }

    /** The songs' exact milliseconds are added up and rounded once, never song by song. */
    @Test fun discLengthAddsExactMillisecondsAndRoundsOnce() {
        // 40 songs of 1:29.7 are 59:48, "1h 0m"; their whole seconds would add up to 59:20, "59m".
        val songs = List(45) { Song("s$it", "T", discNumber = 1 + it / 40, track = it, duration = 89, durationMs = 89_700) }
        assertEquals("40 songs · 1h 0m", (AlbumSections.rows(songs).first() as AlbumRow.Disc).facts)
    }

    @Test fun segnoDiscLengthWinsOverTheSongsSum() {
        val songs = listOf(song("1", 1, 1, 60), song("2", 2, 1, 60))
        val rows = AlbumSections.rows(songs, mapOf(2 to 45 * 60_000L))
        assertEquals("1 song · 1m", (rows[0] as AlbumRow.Disc).facts)
        assertEquals("1 song · 45m", (rows[2] as AlbumRow.Disc).facts)
    }

    /** Only the name is drawn in caps (the Mac's `DiscSectionHeading`); TalkBack hears the length spelled out. */
    @Test fun nameFactsAndSpokenLabel() {
        val disc = AlbumRow.Disc(1, null, 7, (3600 + 18 * 60 + 10) * 1000L)
        assertEquals("Disc 1", disc.name)
        assertEquals("7 songs · 1h 18m", disc.facts)
        assertEquals("Disc 1, 7 songs, 1 hour 18 minutes", disc.spokenLabel)
        assertEquals("Disc 2, 1 song, 1 minute", AlbumRow.Disc(2, null, 1, 30_000).spokenLabel)
        assertEquals("Disc 3, 3 songs", AlbumRow.Disc(3, null, 3, 0).spokenLabel)
    }

    @Test fun groupRemovalIncludesAllVisibleOccurrences() {
        val entries = listOf("a", "a", "a", "b", "b").mapIndexed { i, album -> QueueEntry("s$i", albumId = album) }.inAlbumOrder()
        val groups = TrackListPresentation.queueGroups(entries)
        assertEquals(0..2, groups[0].removableRange())
        assertEquals(3..3, groups[1].removableRange())
        assertEquals(4..4, groups[2].removableRange())
    }
}
