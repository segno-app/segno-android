package io.github.segno_app.core.segno

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Segno sends `file.bitRate` in bit/s (§2.10); the format line shows kbps ("FLAC 912", not "FLAC 912345"). */
class SegnoBitRateTest {
    private fun song(bitRate: Int?) = SegnoMapping.song(SegnoSong("s1", "Song", file = SegnoFile(suffix = "flac", bitRate = bitRate)))

    @Test fun aFlacBitRateInBitPerSecondBecomesKbps() = assertEquals(912, song(912_345).bitRate)
    @Test fun roundsToTheNearestKbps() = assertEquals(129, song(128_500).bitRate)
    @Test fun noOrZeroBitRateIsUnknown() { assertNull(song(null).bitRate); assertNull(song(0).bitRate) }
}
