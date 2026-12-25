package io.github.segno_app.core.library

import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.model.Song
import io.github.segno_app.core.testing.inAlbumOrder
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class TrackListPresentationTest {
    @Test fun swiftQueueAndPlaylistBoundaries() {
        val cases = listOf(emptyList(), listOf("a"), listOf("a", "a", "b", "c", "c"),
            listOf(null, null, "", " ", "a", " a "), listOf("a", "b", "a"), listOf("a", "a", "a", "a"),
            listOf(" A ", "A", "a", "a"), listOf("a", "a", null, "a", "a"), listOf("\u200ba", "a", "\u001ca", "a"))
        val golden = javaClass.getResourceAsStream("/track-list/group-sizes.txt")!!.bufferedReader().readLines()
        cases.forEachIndexed { case, ids ->
            // Duplicate song IDs and out-of-order/multidisc numbers must not change boundaries.
            val entries = ids.mapIndexed { i, id -> QueueEntry("duplicate", albumId = id, trackNumber = 9 - i, discNumber = i % 2 + 1) }
            val songs = ids.mapIndexed { i, id -> Song("duplicate", "Track", albumId = id, track = 9 - i, discNumber = i % 2 + 1) }
            assertEquals(golden[case], io.github.segno_app.core.playback.AlbumSequenceResolver.groups(ids).joinToString(",") { it.range.count().toString() })
            val presentation = golden[case].split(",").filter { it.isNotEmpty() }.flatMap {
                val size = it.toInt(); if (size < 3) List(size) { 1 } else listOf(size)
            }
            assertEquals(presentation, TrackListPresentation.queueGroups(entries).map { it.entries.size })
            assertEquals(presentation, TrackListPresentation.playlistGroups(songs).map { it.songs.size })
            assertEquals(entries, TrackListPresentation.queueGroups(entries).flatMap { it.entries })
            assertEquals(songs, TrackListPresentation.playlistGroups(songs).flatMap { it.songs })
        }
    }

    @Test fun playlistShuffleMovesWholeRunsAndPreservesOccurrences() {
        val songs = listOf("a", "a", "b", "c", "c", "a", null, null).mapIndexed { i, album ->
            Song("$i", "Track", albumId = album)
        }
        val groups = TrackListPresentation.playlistGroups(songs).map { it.songs }
        repeat(30) { seed ->
            val shuffled = TrackListPresentation.shuffledPlaylist(songs, Random(seed))
            assertEquals(songs.toSet(), shuffled.toSet())
            assertEquals(songs.size, shuffled.size)
            groups.forEach { group ->
                val at = shuffled.indexOf(group.first())
                assertEquals(group, shuffled.subList(at, at + group.size))
            }
        }
        assertNotEquals(songs, TrackListPresentation.shuffledPlaylist(songs, Random(1)))
    }

    // ---- the queue's album blocks: 3 or more of one album in a row, any track order (design spec §10 Grouping) ----

    private fun track(n: Int?, disc: Int? = null, album: String = "a") = QueueEntry("s$n-$disc", albumId = album, trackNumber = n, discNumber = disc)
    private fun sizes(entries: List<QueueEntry>) = TrackListPresentation.queueGroups(entries).map { it.entries.size }

    /** BP-Q-07's own examples (api-v1 §7.9.15, Segno v0.37.1), tracks in queue order. */
    @Test fun theContractsExamples() {
        assertEquals(listOf(3), sizes(listOf(track(1), track(2), track(3))))
        assertEquals(listOf(3), sizes(listOf(track(2), track(3), track(4))))
        assertEquals(listOf(3), sizes(listOf(track(3), track(1), track(2))))
        assertEquals(listOf(1, 1), sizes(listOf(track(1), track(2))))
        assertEquals(listOf(1, 1, 1, 1), sizes(listOf(track(1), track(2), track(3, album = "b"), track(3))))
        assertEquals(listOf(3, 1, 3), sizes(listOf(track(1), track(2), track(3), track(9, album = "b"), track(1), track(2), track(3))))
    }

    @Test fun discsAndTrackNumbersDoNotMatter() {
        assertEquals(listOf(3), sizes(listOf(track(1, 2), track(2, 2), track(3, 2))))
        assertEquals(listOf(3), sizes(listOf(track(null), track(null), track(null))))
        assertEquals(listOf(4), sizes(listOf(track(1, 1), track(2, 1), track(3, 1), track(2, 2))))
    }

    @Test fun theSameAlbumTwiceInARowIsOneBlock() =
        assertEquals(listOf(6), sizes(listOf(track(1), track(2), track(3), track(1), track(2), track(3))))

    @Test fun noAlbumIsNeverABlock() {
        assertEquals(listOf(1, 1, 1), sizes(listOf(track(1, album = ""), track(2, album = ""), track(3, album = ""))))
        assertEquals(listOf(1, 1, 1), sizes(listOf(track(1, album = " "), track(2, album = " "), track(3, album = " "))))
        assertEquals(listOf(1, 1, 1), sizes(List(3) { QueueEntry("n$it", albumId = null, trackNumber = it + 1) }))
    }

    @Test fun movingAndDeletingReformsGroups() {
        val entries = listOf("a", "b", "a").map { QueueEntry("duplicate", albumId = it) }
        assertTrue(TrackListPresentation.queueGroups(entries).all { it.isStandalone })
        assertEquals(listOf(1, 1), TrackListPresentation.queueGroups(listOf(entries[0], entries[2])).map { it.entries.size })
        assertEquals(listOf(1, 1, 1), TrackListPresentation.queueGroups(listOf(entries[0], entries[2], entries[1])).map { it.entries.size })
    }
    @Test fun festivalSetGroupsOnlyThreeRunsAndShufflesAtLeastTwoUnits() {
        val songs = io.github.segno_app.core.testing.FestivalSetlist.songs
        val groups = TrackListPresentation.playlistGroups(songs)
        assertEquals(listOf(1, 1, 1, 3, 1, 1, 1, 1, 3, 1, 1), groups.map { it.songs.size })
        assertTrue(TrackListPresentation.canShufflePlaylist(groups))
        assertTrue(TrackListPresentation.canShufflePlaylist(TrackListPresentation.playlistGroups(songs.take(2))))
        assertFalse(TrackListPresentation.canShufflePlaylist(TrackListPresentation.playlistGroups(songs.subList(3, 6))))
        assertFalse(TrackListPresentation.canShufflePlaylist(emptyList()))
        val queue = songs.map { QueueEntry(it.id, albumId = it.albumId) }.inAlbumOrder()
        assertEquals(groups.map { it.startIndex to it.songs.size },
            TrackListPresentation.queueGroups(queue).map { it.startIndex to it.entries.size })
        repeat(30) { seed ->
            val shuffled = TrackListPresentation.shuffledPlaylist(songs, Random(seed))
            assertEquals(songs.toSet(), shuffled.toSet())
            groups.filterNot { it.isStandalone }.forEach { run ->
                val first = shuffled.indexOf(run.songs.first())
                assertEquals(run.songs, shuffled.subList(first, first + run.songs.size))
            }
        }
    }

}
