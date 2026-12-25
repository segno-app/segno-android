package io.github.segno_app.android.artwork

import org.junit.Assert.*
import org.junit.Test

class CoverGuardTest {
    @Test fun compliantCoversPassUnchanged() {
        val bytes = ByteArray(30_000)
        assertSame(bytes, CoverGuard.fit(bytes, 288, CoverGuard.BROWSE_MAX_BYTES, { _, _ -> fail(); null }, { 288 }))
    }

    /** The re-encode decodes straight to this size (ImageDecoder target), aspect kept, never up. */
    @Test fun theShrinkTargetHoldsTheLongestEdgeAndKeepsTheAspect() {
        assertEquals(1024 to 1024, CoverGuard.shrinkTarget(1440, 1440, 1024))
        assertEquals(1024 to 512, CoverGuard.shrinkTarget(3000, 1500, 1024))
        assertEquals(384 to 768, CoverGuard.shrinkTarget(1500, 3000, 768))
        assertEquals(900 to 900, CoverGuard.shrinkTarget(900, 900, 1024))
        assertEquals(1024 to 1, CoverGuard.shrinkTarget(4000, 2, 1024))
    }

    /** The provider's type follows the bytes it serves (Segno sends WebP; re-encodes and the placeholder are JPEG). */
    @Test fun theTypeFollowsTheBytes() {
        val webp = "RIFF".toByteArray() + byteArrayOf(1, 2, 3, 4) + "WEBPVP8 ".toByteArray()
        assertEquals("image/webp", CoverGuard.mimeType(webp))
        assertEquals("image/png", CoverGuard.mimeType(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)))
        assertEquals("image/jpeg", CoverGuard.mimeType(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())))
        assertEquals("image/jpeg", CoverGuard.mimeType(ByteArray(3)))
    }

    @Test fun edgesStepDownFromTheLimitAndStayInRange() {
        assertEquals(listOf(288, 216, 144, 72, 64), CoverGuard.edges(288))
        assertEquals(listOf(512, 384, 256, 128, 64), CoverGuard.edges(512))
        assertEquals(listOf(64), CoverGuard.edges(64))
    }

    @Test fun a3000pxCoverAndAFiveMegabyteJpegAreShrunkNotDropped() {
        for ((size, edge) in listOf(8_000 to 3000, 5_000_000 to 3000, 5_000_000 to 400)) {
            val tried = mutableListOf<Int>()
            val out = CoverGuard.fit(ByteArray(size), 512, CoverGuard.BROWSE_MAX_BYTES, { _, e -> tried += e; ByteArray(40_000) }, { edge })
            assertEquals(40_000, out!!.size)
            assertEquals(listOf(512), tried)
        }
    }

    @Test fun keepsSteppingDownUntilTheBytesFit() {
        val out = CoverGuard.fit(ByteArray(2_000_000), 512, 100_000, { _, e -> ByteArray(if (e > 200) 300_000 else 90_000) }, { 4000 })
        assertEquals(90_000, out!!.size)
    }

    @Test fun onlyUndecodableOrUnshrinkableDataYieldsNull() {
        assertNull(CoverGuard.fit(ByteArray(10), 512, 1000, { _, _ -> ByteArray(1) }, { null }))
        assertNull(CoverGuard.fit(ByteArray(2_000_000), 512, 1000, { _, _ -> null }, { 4000 }))
    }
}
