package io.github.segno_app.core.plays

import org.junit.Assert.*
import org.junit.Test

/** Segno Connect §2.13 play rule: half the song or 4 minutes of forward progress, songs over 30 s, seeks add nothing. */
class PlayTrackerTest {
    private val plays = mutableListOf<PlayTracker.Play>()
    private val t = PlayTracker { plays += it }
    private var elapsed = 0L

    private fun at(occ: Any, pos: Long, playing: Boolean = true, dur: Long = 200_000, seeks: Long = 0, song: String = "so_1") {
        t.sample(occ, song, dur, pos, playing, seeks, elapsed, 1_000_000 + elapsed)
    }
    @Test fun halfTheSongCountsOnce() {
        at("a", 0)
        elapsed += 60_000; at("a", 60_000)
        assertTrue(plays.isEmpty())
        elapsed += 40_000; at("a", 100_000)
        assertEquals(1, plays.size)
        assertEquals(100_000L, plays[0].playedMs)
        elapsed += 50_000; at("a", 150_000)
        assertEquals("once per start", 1, plays.size)
    }

    @Test fun fourMinutesCapAndShortSongs() {
        at("long", 0, dur = 900_000)
        elapsed += 240_000; at("long", 240_000, dur = 900_000)
        assertEquals(1, plays.size)
        at("short", 0, dur = 30_000)
        elapsed += 26_000; at("short", 26_000, dur = 30_000)
        assertEquals("30 s: not yet at 26 s", 1, plays.size)
        elapsed += 1_000; at("short", 27_000, dur = 30_000)
        assertEquals("30 s or less counts at 90 %", 2, plays.size)
    }

    /** Segno's rule: a song of 30 s or less counts once 90 % was heard; above 30 s half the song (or 4 min). */
    @Test fun shortSongsCountAtNinetyPercent() {
        assertFalse(PlayTracker.counts(20_000, 17_000))
        assertTrue(PlayTracker.counts(20_000, 18_000))
        assertFalse(PlayTracker.counts(30_000, 26_999))
        assertTrue(PlayTracker.counts(30_000, 27_000))
        assertFalse(PlayTracker.counts(31_000, 15_499))
        assertTrue(PlayTracker.counts(31_000, 15_500))
        at("s", 0, dur = 20_000)
        elapsed += 17_000; at("s", 17_000, dur = 20_000)
        assertTrue("not at 17 s", plays.isEmpty())
        elapsed += 1_000; at("s", 18_000, dur = 20_000)
        assertEquals("at 18 s", 1, plays.size)
    }

    @Test fun seeksAndPausesAddNothing() {
        at("a", 0)
        elapsed += 20_000; at("a", 20_000)
        elapsed += 1_000; at("a", 150_000, seeks = 1)
        assertTrue("a seek forward adds nothing", plays.isEmpty())
        at("a", 150_000, playing = false, seeks = 1)
        elapsed += 600_000; at("a", 150_000, playing = false, seeks = 1)
        assertTrue("paused time adds nothing", plays.isEmpty())
        at("a", 150_000, playing = true, seeks = 1)
        elapsed += 80_000; at("a", 230_000, seeks = 1)
        assertEquals("20 s + 80 s forward = 100 s = half", 1, plays.size)
    }

    @Test fun aRepeatIsANewStart() {
        at("a", 0); elapsed += 100_000; at("a", 100_000)
        at("b", 0); elapsed += 100_000; at("b", 100_000)
        assertEquals(2, plays.size)
    }

    @Test fun aPositionJumpWithoutSeekAddsAtMostTheElapsedTime() {
        at("a", 0)
        elapsed += 10_000; at("a", 190_000)
        assertTrue(plays.isEmpty())
    }

    @Test fun theTimeToTheThresholdLetsTheCallerSampleRightAfterIt() {
        at("a", 0, dur = 45_000)
        assertEquals(22_500L, t.untilThresholdMs())
        elapsed += 20_000; at("a", 20_000, dur = 45_000)
        assertEquals(2_500L, t.untilThresholdMs())
        elapsed += 2_800; at("a", 22_800, dur = 45_000)
        assertEquals(1, plays.size)
        assertNull("counted", t.untilThresholdMs())
        at("short", 0, dur = 30_000)
        assertEquals("90 % of a short song", 27_000L, t.untilThresholdMs())
    }

    /** wide-layouts §2: Continue starts a song at its saved point; only the progress from there counts, never 0..start. */
    @Test fun aMidSongStartCountsOnlyTheProgressFromThere() {
        at("c", 69_000)
        elapsed += 1_000; at("c", 70_000)
        assertEquals("the start position is no progress", 99_000L, t.untilThresholdMs())
        elapsed += 98_000; at("c", 168_000)
        assertTrue(plays.isEmpty())
        elapsed += 1_000; at("c", 169_000)
        assertEquals(1, plays.size)
        assertEquals(100_000L, plays[0].playedMs)
    }
}
