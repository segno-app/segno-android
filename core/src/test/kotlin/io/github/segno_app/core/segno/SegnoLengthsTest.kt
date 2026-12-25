package io.github.segno_app.core.segno

import io.github.segno_app.core.model.Song
import org.junit.Assert.assertEquals
import org.junit.Test

/** Lengths keep Segno's exact milliseconds (§4.5 Song `durationMs`, Album `discs`). */
class SegnoLengthsTest {
    @Test fun aSongKeepsItsExactLengthAndWholeSecondsAreTheFallback() {
        val song = SegnoMapping.song(SegnoSong("s1", "Song", durationMs = 89_700))
        assertEquals(89, song.duration)
        assertEquals(89_700L, song.lengthMs)
        assertEquals(89_000L, Song("s2", "Old", duration = 89).lengthMs)
        assertEquals(0L, Song("s3", "Unknown").lengthMs)
    }

    @Test fun discLengthsAreKeyedAsTheAlbumPageNumbersDiscs() {
        val album = SegnoMapping.album(SegnoAlbum("a1", "Album", discs = listOf(SegnoDisc(null, 1_000), SegnoDisc(1, 2_000),
            SegnoDisc(2, 45 * 60_000L), SegnoDisc(3, 0))))
        assertEquals(mapOf(1 to 3_000L, 2 to 45 * 60_000L), album.discLengthsMs)
    }
}
