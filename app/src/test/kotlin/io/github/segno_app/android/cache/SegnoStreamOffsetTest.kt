package io.github.segno_app.android.cache

import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.playback.StreamOffset
import io.github.segno_app.core.playback.TrackSource
import io.github.segno_app.core.segno.MediaFeatures
import io.github.segno_app.core.segno.MediaRequest
import io.github.segno_app.core.segno.MediaRequests
import org.junit.Assert.*
import org.junit.Test

/**
 * ADR-015 §2 "offsetMs replaces timeOffset": the per-occurrence offset of
 * [TrackByteSource.Factory] counts in ms and needs no capability query (support is `features.transcode`, which already
 * chose Opus). The first open that succeeds still pins it for every later open; an original's answer is no fallback any
 * more (MP-2e goes). The end cap itself is [StreamOffset.endFrames] (core `StreamOffsetTest`).
 */
class SegnoStreamOffsetTest {
    private val opus = TrackSource.Remote("so_1", StreamFormat.OPUS_128)

    /** Opening is decided without any request: nothing here may be asked. */
    private object NoRequests : MediaRequests {
        override fun stream(source: TrackSource.Remote): MediaRequest = error("not opened in this test")
        override fun download(songId: String, format: StreamFormat): MediaRequest = error("not a download")
        override fun features(): MediaFeatures? = error("no capability or feature query at open")
        override fun contentHash(songId: String): String? = error("not a download")
        override fun unauthorized() = error("no answer")
    }

    @Test fun aLoadAt83456MsOpensTheOpusStreamAtOffsetMs83456() {
        val factory = TrackByteSource.Factory(opus, NoRequests, StreamOffset.requestMs(opus, 83_456))
        assertEquals("nothing opened yet", 0L, factory.startOffsetUs)
        assertTrue(factory.mayStartAtOffset)
        val first = factory.opening()
        assertEquals(opus.copy(offsetMs = 83_456), first)
        factory.opened(first)
        assertEquals("position mapping counts from the offset in ms", 83_456_000L, factory.startOffsetUs)
        assertFalse(factory.mayStartAtOffset)
        assertEquals("a retry or reopen reads the same stream", first, factory.opening())
        assertEquals("the item's own source keeps no offset", opus, factory.source)
    }

    @Test fun aLoadAt400MsOpensFromZero() {
        val factory = TrackByteSource.Factory(opus, NoRequests, StreamOffset.requestMs(opus, 400))
        assertEquals(opus, factory.opening())
        factory.opened(factory.opening())
        assertEquals(0L, factory.startOffsetUs)
        assertFalse(factory.mayStartAtOffset)
    }

    /** Segno never passes an original through with an offset: an answer of another type is no fallback. */
    @Test fun anAnswerWithAnotherTypeIsNoFallback() {
        val factory = TrackByteSource.Factory(opus, NoRequests, 8_250)
        val first = factory.opening()
        factory.opened(first)
        assertEquals(8_250_000L, factory.startOffsetUs)
        assertEquals(opus, factory.source)
    }

    @Test fun originalsAndCachedFilesNeverCarryAnOffset() {
        val original = opus.copy(format = StreamFormat.RAW)
        assertEquals(original, TrackByteSource.Factory(original, NoRequests, 83_456).opening())
        val file = TrackSource.CachedFile("/cache/song.opus")
        assertEquals(file, TrackByteSource.Factory(file, NoRequests, 83_456).opening())
        assertEquals(0L, TrackByteSource.Factory(file, NoRequests, 83_456).startOffsetUs)
    }
}
