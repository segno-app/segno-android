package io.github.segno_app.core.playback

/**
 * ADR-015 §2: Segno's `offsetMs` (§6.1) replaces a whole-second `timeOffset`. A load at a position in an
 * uncached Opus stream asks the transcode to start there, in ms; a position in the first second starts from 0 (a stream
 * from 0 is cached by the server and can seek, an offset stream cannot).
 */
object StreamOffset {
    /** `offsetMs` to ask the stream of [source] for a load at [startPositionMs]; 0 = from the start. */
    fun requestMs(source: TrackSource, startPositionMs: Long): Long =
        if (source is TrackSource.Remote && source.format == StreamFormat.OPUS_128 && source.offsetMs == 0L &&
            startPositionMs >= 1_000) startPositionMs else 0

    /**
     * The end cap of an offset stream in song frames (48 kHz): Segno ends it at `ceil(sampleCount × 48000 / sampleRate)
     * − offsetMs × 48` (`segno internal/media/opus.go`), so the song ends at the stream's [lastGranule] + `offsetMs × 48`.
     */
    fun endFrames(lastGranule: Long, offsetMs: Long): Long = lastGranule + offsetMs * 48
}
