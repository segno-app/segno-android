package io.github.segno_app.core.playback

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ADR-015 §2 "offsetMs replaces timeOffset": a load at a position in an uncached Opus
 * stream asks Segno's `offsetMs` (§6.1) in ms, not whole seconds; the first second starts from 0; the end cap counts
 * from the offset in ms (Segno `internal/media/opus.go`: an offset stream ends `offsetMs × 48` frames early).
 */
class StreamOffsetTest {
    private val opus = TrackSource.Remote("so_1", StreamFormat.OPUS_128)

    @Test fun aLoadAt83456MsAsksOffsetMs83456() {
        assertEquals(83_456L, StreamOffset.requestMs(opus, 83_456))
    }

    @Test fun aLoadInTheFirstSecondStartsFromZero() {
        assertEquals(0L, StreamOffset.requestMs(opus, 400))
        assertEquals(0L, StreamOffset.requestMs(opus, 999))
        assertEquals(1_000L, StreamOffset.requestMs(opus, 1_000))
        assertEquals(0L, StreamOffset.requestMs(opus, 0))
    }

    @Test fun originalsCachedFilesAndStreamsAlreadyAtAnOffsetAskNone() {
        assertEquals("an original seeks with Range", 0L, StreamOffset.requestMs(opus.copy(format = StreamFormat.RAW), 83_456))
        assertEquals(0L, StreamOffset.requestMs(TrackSource.CachedFile("/cache/x.opus"), 83_456))
        assertEquals(0L, StreamOffset.requestMs(opus.copy(offsetMs = 5_000), 83_456))
    }

    /** End frames = the stream's last granule + 83 456 × 48, so the gapless hand-over is the same with and without an offset. */
    @Test fun theEndCapAddsTheOffsetInFramesAt48kHz() {
        assertEquals(1_000_000L + 83_456L * 48, StreamOffset.endFrames(1_000_000, 83_456))
        assertEquals(1_000_000L, StreamOffset.endFrames(1_000_000, 0))
        // The whole-second rounding is gone: 83 456 ms is not 83 s.
        assertEquals(456L * 48, StreamOffset.endFrames(0, 83_456) - StreamOffset.endFrames(0, 83_000))
    }
}
