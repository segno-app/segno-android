package io.github.segno_app.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

/** BP-CONN-28: the pie's share, the Mac's `AlbumProgress` (the Mac app's `DiscographyOrderTests`, "stopped at song 7"). */
class AlbumResumeTest {
    @Test fun theShareIsTheWholeSongsBeforeThePointPlusThePartOfItsSong() {
        assertEquals("the Mac's case: song 7 of 10, half heard", .65f, AlbumResume("s7", 6, 30_000, 60_000).fraction(10), 1e-4f)
        assertEquals(0f, AlbumResume("s1", 0).fraction(12), 1e-4f)
        assertEquals("no duration: the song counts as not started", .5f, AlbumResume("s3", 2, 30_000, 0).fraction(4), 1e-4f)
        assertEquals("a position past the song's end is the whole song", 1f, AlbumResume("s1", 0, 90_000, 60_000).fraction(1), 1e-4f)
        assertEquals("no song count: the point's own song is the last", .5f, AlbumResume("s2", 1, 0, 60_000).fraction(null), 1e-4f)
        assertEquals("an index past the count stretches the count", .75f, AlbumResume("s4", 3, 0, 60_000).fraction(2), 1e-4f)
        assertEquals("a negative index reads as the first song", 0f, AlbumResume("s1", -2).fraction(5), 1e-4f)
    }

    /** wide-layouts §2: the phone's and the car's Continue start only the point's own song mid-song. */
    @Test fun onlyThePointsOwnSongStartsAtItsSavedPosition() {
        val point = AlbumResume("s3", 2, 69_000, 301_000)
        assertEquals(69_000L, point.startMs("s3"))
        assertEquals("another song starts at 0:00", 0L, point.startMs("s4"))
        assertEquals(0L, point.startMs(null))
        assertEquals("a negative point is clamped", 0L, AlbumResume("s3", 2, -5).startMs("s3"))
    }
}
