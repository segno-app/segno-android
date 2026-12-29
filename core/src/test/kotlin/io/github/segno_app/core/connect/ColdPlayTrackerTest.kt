package io.github.segno_app.core.connect

import io.github.segno_app.core.playback.*
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ColdPlayTrackerTest {
    private fun entry(songId: String, durMs: Long = 180_000L) = QueueEntry(
        id = UUID.randomUUID(),
        songId = songId,
        title = songId,
        artist = "Artist",
        album = "Album",
        albumId = "al_1",
        durationMs = durMs,
        source = TrackSource.CachedFile("/tmp/$songId.flac"),
    )

    private fun occ(e: QueueEntry) = Occurrence(
        entry = e,
        albumSequence = null,
        item = EngineItem(OccurrenceId(), e.source, 0.0),
    )

    @Test
    fun recordsPlayAfter60sEvenWhenUserPressesManualNext() {
        val e1 = entry("so_1", 180_000L)
        val e2 = entry("so_2", 180_000L)
        val o1 = occ(e1)
        val o2 = occ(e2)
        val ids = ArrayDeque(listOf("cold-1", "cold-2"))
        val tracker = ColdPlayTracker(nextId = { ids.removeFirst() })

        val s1 = PlaybackState(queue = listOf(e1, e2), currentIndex = 0, currentOccurrence = o1, isPlaying = true, status = "Playing")
        assertNull(tracker.observe(s1, 0L, 1_000L, 100_000L))
        assertNull(tracker.sample(s1, 30_000L, 31_000L, 130_000L))

        val qualified = tracker.sample(s1, 60_000L, 61_000L, 160_000L)
        assertNotNull("60 s threshold should qualify cold-offline play", qualified)
        assertEquals("cold-1", qualified!!.playInstanceId)
        assertEquals("so_1", qualified.songId)

        // Continuing to 90 s and pressing manual Next must NOT double-count.
        assertNull(tracker.sample(s1, 90_000L, 91_000L, 190_000L))
        val s2 = PlaybackState(queue = listOf(e1, e2), currentIndex = 1, currentOccurrence = o2, isPlaying = true, status = "Playing")
        assertNull(tracker.observe(s2, 0L, 91_100L, 190_100L))
    }

    @Test
    fun pauseResumeAccumulatesAcrossPauseAndIgnoresSeekJump() {
        val e1 = entry("so_1", 240_000L)
        val o1 = occ(e1)
        val tracker = ColdPlayTracker(nextId = { "cold-pause" })

        val playing = PlaybackState(queue = listOf(e1), currentIndex = 0, currentOccurrence = o1, isPlaying = true, status = "Playing")
        val paused = playing.copy(isPlaying = false, status = "Paused")

        assertNull(tracker.observe(playing, 0L, 0L, 10_000L))
        // Seek jump from 0 -> 100_000 in 500 ms must be ignored.
        assertNull(tracker.sample(playing, 100_000L, 500L, 10_500L))
        // Listen 40 s (100_000 -> 140_000), then pause.
        assertNull(tracker.sample(playing, 140_000L, 40_500L, 50_500L))
        assertNull(tracker.observe(paused, 140_000L, 40_600L, 50_600L))
        // Wait 2 minutes paused, resume, listen 20 s -> total 60 s qualifies!
        assertNull(tracker.observe(playing, 140_000L, 160_600L, 170_600L))
        val qualified = tracker.sample(playing, 160_000L, 180_600L, 190_600L)
        assertNotNull("40 s + 20 s across pause should qualify", qualified)
        assertEquals("cold-pause", qualified!!.playInstanceId)
    }

    @Test
    fun shortTrackNaturalCompletionRecordsOnceAndHandoverPreservesAttemptIdentity() {
        val shortEntry = entry("so_short", 20_000L)
        val longEntry = entry("so_long", 200_000L)
        val oShort = occ(shortEntry)
        val oLong = occ(longEntry)
        val ids = ArrayDeque(listOf("cold-short", "cold-long"))
        val tracker = ColdPlayTracker(nextId = { ids.removeFirst() })

        val s1 = PlaybackState(queue = listOf(shortEntry, longEntry), currentIndex = 0, currentOccurrence = oShort, isPlaying = true, status = "Playing")
        assertNull(tracker.observe(s1, 0L, 0L, 1_000L))
        assertNull(tracker.sample(s1, 20_000L, 20_000L, 21_000L))

        val s2 = PlaybackState(
            queue = listOf(shortEntry, longEntry),
            currentIndex = 1,
            currentOccurrence = oLong,
            completedPlayback = CompletedPlayback(shortEntry.songId, null),
            isPlaying = true,
            status = "Playing",
        )
        val completed = tracker.observe(s2, 0L, 20_100L, 21_100L)
        assertNotNull("short track natural end should qualify", completed)
        assertEquals("cold-short", completed!!.playInstanceId)
        assertEquals("so_short", completed.songId)

        // Listen 45 s of longEntry, then hand over to online Connect -> preserves playInstanceId and heardMs=45_000!
        val (maybePlay, handover) = tracker.prepareHandover(s2, 45_000L, 65_100L, 66_100L)
        assertNull(maybePlay)
        assertNotNull(handover)
        assertEquals("cold-long", handover!!.playInstanceId)
        assertEquals(45_000L, handover.heardMs)
        assertFalse(handover.recorded)
    }
}
