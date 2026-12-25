package io.github.segno_app.android.artwork

import io.github.segno_app.core.segno.CoverClass
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Large covers decode at most at the screen width (the sleeve, the album header and the artist
 * banner draw full width, cropped), small and medium as sent; the bitmap cache holds 128 MiB. Pure size math, no pixels.
 */
class CoverDecodeTest {
    private val s25 = 1080

    @Test fun largeDecodesAtTheScreenWidth() {
        assertEquals(1080 to 1080, CoverDecode.target(1440, 1440, CoverClass.LARGE, s25))
        // A non-square cover: the shorter edge reaches the width, so the full-width crop stays sharp.
        assertEquals(1440 to 1080, CoverDecode.target(1920, 1440, CoverClass.LARGE, s25))
        // Never upscaled: a 1024 copy (an old stored size or a smaller original) decodes as sent.
        assertEquals(1024 to 1024, CoverDecode.target(1024, 1024, CoverClass.LARGE, s25))
        // A 1440 px wide phone decodes the whole 1440.
        assertEquals(1440 to 1440, CoverDecode.target(1440, 1440, CoverClass.LARGE, 1440))
    }

    @Test fun smallAndMediumDecodeAsSent() {
        assertEquals("today's Segno sends 288 for small", 288 to 288, CoverDecode.target(288, 288, CoverClass.SMALL, s25))
        assertEquals(192 to 192, CoverDecode.target(192, 192, CoverClass.SMALL, s25))
        assertEquals(472 to 472, CoverDecode.target(472, 472, CoverClass.MEDIUM, s25))
    }

    /** AA-2 guard kept: an original (a server ignoring `size`) or a larger stored copy decodes down to the class edge. */
    @Test fun twiceTheClassOrMoreDecodesDownToTheClass() {
        assertEquals(192 to 192, CoverDecode.target(472, 472, CoverClass.SMALL, s25))
        assertEquals(472 to 472, CoverDecode.target(1440, 1440, CoverClass.MEDIUM, s25))
        assertEquals(472 to 708, CoverDecode.target(2000, 3000, CoverClass.MEDIUM, s25))
    }

    @Test fun anExtremeShapeDecodesWithinTheLimit() {
        val (w, h) = CoverDecode.target(1000, 65_535, CoverClass.LARGE, s25)
        assertEquals(true, w > 0 && w.toLong() * h <= CoverDecode.MAX_PIXELS)
        for ((width, height) in listOf(1 to 100_000_000, 100_000_000 to 1, 100 to 2_000_000_000)) {
            val (tw, th) = CoverDecode.target(width, height, CoverClass.LARGE, s25)
            assertEquals("$width x $height", true, tw > 0 && th > 0 && tw.toLong() * th <= CoverDecode.MAX_PIXELS)
        }
    }

    @Test fun theBitmapCacheHolds128MiB() {
        assertEquals(128 * 1024 * 1024, CoverDecode.MEMORY_CACHE_BYTES)
    }
}
