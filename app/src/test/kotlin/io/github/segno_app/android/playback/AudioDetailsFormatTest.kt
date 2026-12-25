package io.github.segno_app.android.playback

import io.github.segno_app.core.playback.*
import org.junit.Assert.*
import org.junit.Test

/**
 * The Now Playing chip names the file that plays in Segno's album `audioFormat` form: lossless as codec,
 * bit depth and kHz, lossy as codec and kbps; read out in words, ", streaming" while it streams.
 */
class AudioDetailsFormatTest {
    private val stream = TrackSource.Remote("s", StreamFormat.RAW)
    private val cached = TrackSource.CachedFile("/cache/x.raw")
    private fun input(source: TrackSource? = stream, engine: EngineDetails? = null, suffix: String? = "flac", serverKbps: Int? = null,
        bits: Int? = null, hz: Int? = null) =
        AudioDetailsInput(serverSuffix = suffix, source = source, engine = engine, serverBitRateKbps = serverKbps, bitDepth = bits, sampleRateHz = hz)
    private fun chip(i: AudioDetailsInput) = AudioDetailsFormat.playingFormat(i)
    private fun spoken(i: AudioDetailsInput) = AudioDetailsFormat.playingFormatSpoken(i)
    private fun engine(codec: String, bitrate: Int?) = EngineDetails(codec, bitrate, null, null, 0)
    private val flac = engine("audio/flac", null)
    private val opus = engine("audio/opus", 128_000)

    /** Lossless: the server's bit depth and sample rate, never kbps; kHz exactly as Segno writes it. */
    @Test fun losslessShowsBitDepthAndKilohertz() {
        for (source in listOf(stream, cached)) {
            assertEquals("FLAC 16/44.1", chip(input(source, flac, serverKbps = 912, bits = 16, hz = 44_100)))
            assertEquals("FLAC 24/96", chip(input(source, flac, bits = 24, hz = 96_000)))
            assertEquals("FLAC 24/88.2", chip(input(source, flac, bits = 24, hz = 88_200)))
            assertEquals("FLAC 24/192", chip(input(source, flac, bits = 24, hz = 192_000)))
            assertEquals("FLAC 24/176.4", chip(input(source, flac, bits = 24, hz = 176_400)))
            assertEquals("FLAC 24/352.8", chip(input(source, flac, bits = 24, hz = 352_800)))
            assertEquals("FLAC 16/22.05", chip(input(source, flac, bits = 16, hz = 22_050)))
            assertEquals("FLAC 16/11.025", chip(input(source, flac, bits = 16, hz = 11_025)))
            assertEquals("ALAC 24/48", chip(input(source, engine("audio/alac", null), suffix = "m4a", bits = 24, hz = 48_000)))
            // WAV decodes to raw PCM: the file type names it.
            assertEquals("WAV 16/44.1", chip(input(source, engine("audio/raw", 1_411_200), suffix = "WAV", bits = 16, hz = 44_100)))
            // Segno names .aif "AIFF".
            assertEquals("AIFF 16/44.1", chip(input(source, engine("audio/raw", 1_411_200), suffix = "AIF", bits = 16, hz = 44_100)))
        }
        // Before the decoder starts, the server's file type names the codec.
        assertEquals("FLAC 24/96", chip(input(engine = null, bits = 24, hz = 96_000)))
        // A bare PCM stream is lossless too (Segno's rule): no kbps.
        assertEquals("PCM 16/44.1", chip(input(engine = engine("audio/raw", 1_411_200), suffix = null, bits = 16, hz = 44_100)))
        assertEquals("PCM", chip(input(engine = engine("audio/raw", 1_411_200), suffix = null)))
    }

    /** Segno's rate-only case: a lossless file with a known rate but no depth. */
    @Test fun losslessWithTheRateAloneShowsKilohertz() {
        for (bits in listOf(null, 0)) {
            assertEquals("FLAC 44.1 kHz", chip(input(source = cached, engine = flac, serverKbps = 912, bits = bits, hz = 44_100)))
            assertEquals("FLAC, 44.1 kilohertz", spoken(input(source = cached, engine = flac, bits = bits, hz = 44_100)))
        }
    }

    @Test fun losslessWithUnknownDepthOrRateShowsJustTheCodec() {
        for ((bits, hz) in listOf(16 to null, null to null, 0 to 0)) {
            assertEquals("FLAC", chip(input(source = cached, engine = flac, serverKbps = 912, bits = bits, hz = hz)))
            assertEquals("FLAC", spoken(input(source = cached, engine = flac, serverKbps = 912, bits = bits, hz = hz)))
        }
        assertEquals("ALAC", chip(input(source = cached, suffix = "alac")))
    }

    @Test fun lossyTakesTheDecodersBitrateElseTheServers() {
        assertEquals("MP3 320", chip(input(engine = engine("audio/mpeg", 320_000), suffix = "mp3", serverKbps = 270)))
        assertEquals("MP3 270", chip(input(engine = engine("audio/mpeg", null), suffix = "mp3", serverKbps = 270)))
        assertEquals("AAC 256", chip(input(engine = engine("audio/mp4a-latm", 256_000), suffix = "m4a", bits = 16, hz = 44_100)))
    }

    /** FX-9: the file that plays is the Opus copy (streamed or cached), so "Opus 128", never the original's depth or rate. */
    @Test fun opusCopyShowsItsOwnBitrateElse128() {
        val noBitrate = opus.copy(bitrate = null)
        for (source in listOf(TrackSource.Remote("s", StreamFormat.OPUS_128), TrackSource.CachedFile("/cache/0123abcd.opus"))) {
            assertEquals("Opus 128", chip(input(source = source, engine = noBitrate, bits = 24, hz = 96_000)))
            // The server's bitRate describes the original, never the copy.
            assertEquals("Opus 128", chip(input(source = source, engine = noBitrate, serverKbps = 900)))
            // What the decoder reports wins over the 128 fallback.
            assertEquals("Opus 96", chip(input(source = source, engine = opus.copy(bitrate = 96_000), serverKbps = 900)))
            // Before the decoder starts, the codec comes from the source.
            assertEquals("Opus 128", chip(input(source = source, bits = 24, hz = 96_000)))
        }
    }

    /** PF-6: an Ogg Opus original reports no bitrate; the chip takes the server's song bitRate. */
    @Test fun opusOriginalTakesTheServersBitRate() {
        val noBitrate = opus.copy(bitrate = null)
        for (path in listOf("/cache/x.raw", "/cache/x.opus.raw", "/cache.opus/x.raw")) {
            assertEquals(path, "Opus 192", chip(input(source = TrackSource.CachedFile(path), engine = noBitrate, suffix = "opus", serverKbps = 192)))
        }
        // A server that ignored format=opus: stored as .opus but decodes as FLAC, so the original's values count.
        assertEquals("FLAC 24/96", chip(input(source = TrackSource.CachedFile("/cache/0123abcd.opus"), engine = flac, bits = 24, hz = 96_000)))
        assertEquals("FLAC 24/96", chip(input(source = TrackSource.Remote("s", StreamFormat.OPUS_128), engine = flac, bits = 24, hz = 96_000)))
    }

    @Test fun lossyWithUnknownBitrateShowsJustTheCodec() {
        for (kbps in listOf(null, 0)) {
            assertEquals("MP3", chip(input(source = cached, engine = engine("audio/mpeg", null), suffix = "mp3", serverKbps = kbps)))
            assertEquals("Opus", chip(input(source = cached, engine = opus.copy(bitrate = null), suffix = "opus", serverKbps = kbps)))
            assertEquals("MP3", spoken(input(source = cached, engine = engine("audio/mpeg", null), suffix = "mp3", serverKbps = kbps)))
        }
        assertEquals("Unknown", chip(input(suffix = null)))
    }

    /** The cloud: only while the song plays from a stream, not from a file on the phone (original or Opus copy). */
    @Test fun streamsOnlyForARemoteSource() {
        assertTrue(AudioDetailsFormat.streams(input(source = stream)))
        assertTrue(AudioDetailsFormat.streams(input(source = TrackSource.Remote("s", StreamFormat.OPUS_128))))
        assertFalse(AudioDetailsFormat.streams(input(source = cached)))
        assertFalse(AudioDetailsFormat.streams(input(source = TrackSource.CachedFile("/cache/0123abcd.opus"))))
    }

    /** The fallback without a current occurrence (the queue's end): the item's own values from its suffix, no cloud. */
    @Test fun metadataOnlyNamesTheSuffixAndNeverStreams() {
        val meta = input(source = null, bits = 24, hz = 96_000)
        assertEquals("FLAC 24/96", chip(meta))
        assertEquals("FLAC, 24 bit, 96 kilohertz", spoken(meta))
        assertFalse(AudioDetailsFormat.streams(meta))
        assertEquals("MP3 320", chip(input(source = null, suffix = "mp3", serverKbps = 320)))
    }

    @Test fun talkBackHearsWordsAndStreaming() {
        assertEquals("FLAC, 24 bit, 96 kilohertz", spoken(input(source = cached, engine = flac, bits = 24, hz = 96_000)))
        assertEquals("FLAC, 16 bit, 44.1 kilohertz, streaming", spoken(input(engine = flac, bits = 16, hz = 44_100)))
        assertEquals("Opus, 128 kilobits per second, streaming", spoken(input(source = TrackSource.Remote("s", StreamFormat.OPUS_128))))
        assertEquals("Opus, 128 kilobits per second", spoken(input(source = TrackSource.CachedFile("/cache/0123abcd.opus"))))
        assertEquals("MP3, 320 kilobits per second", spoken(input(source = cached, engine = engine("audio/mpeg", 320_000), suffix = "mp3")))
    }

    /**
     * The chip's Opus 128 comes from the
     * item's source or its own decoder format, never from a successor's format the player already reports.
     */
    @Test fun aSuccessorsOpusFormatNeverLabelsTheOriginal() {
        assertTrue(AudioDetailsFormat.isItemsFormat("audio/flac", "audio/flac"))
        assertFalse("the successor's Opus, read ahead", AudioDetailsFormat.isItemsFormat("audio/flac", "audio/opus"))
        assertFalse("the item's own extractor has not answered", AudioDetailsFormat.isItemsFormat(null, "audio/opus"))
        // What the engine reports for an original whose successor is Opus: its own codec and values.
        assertEquals("FLAC 16/44.1", chip(input(engine = engine("audio/flac", null), bits = 16, hz = 44_100)))
        assertEquals("FLAC 16/44.1", chip(input(engine = null, bits = 16, hz = 44_100)))
        // Opus 128 only for an Opus source.
        assertEquals("Opus 128", chip(input(source = TrackSource.Remote("s", StreamFormat.OPUS_128), engine = null)))
    }
}
