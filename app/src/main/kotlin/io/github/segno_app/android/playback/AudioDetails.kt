package io.github.segno_app.android.playback

import io.github.segno_app.core.cache.CacheRules
import io.github.segno_app.core.playback.*

/** What the Now Playing format chip needs, gathered on the main thread; no URLs, tokens or hostnames. */
data class AudioDetailsInput(
    val serverSuffix: String?,
    /** Null when only the item's metadata is known (no current occurrence, e.g. at the queue's end): nothing streams. */
    val source: TrackSource?,
    val engine: EngineDetails?,
    /** The server's song bitRate in kbps (`getSong`), used only when the decoder reports none (FLAC, Ogg Opus originals; PF-6). */
    val serverBitRateKbps: Int? = null,
    /** The server's bit depth and sample rate of the original (Segno `file`), for a lossless file's "FLAC 24/96". */
    val bitDepth: Int? = null,
    val sampleRateHz: Int? = null,
) {
    companion object {
        /** From the current item's metadata extras alone (the keys `QueueMediaItems` and `SegnoPlayer.mediaItem` write). */
        fun ofMetadata(extras: android.os.Bundle): AudioDetailsInput {
            fun int(key: String) = extras.takeIf { it.containsKey(key) }?.getInt(key)
            return AudioDetailsInput(extras.getString("formatName"), source = null, engine = null, serverBitRateKbps = int("bitRate"),
                bitDepth = int("bitDepth"), sampleRateHz = int("sampleRate"))
        }
    }
}

/** Pure formatting of the chip text, so it is unit-testable. */
object AudioDetailsFormat {
    fun codecName(mime: String?): String? = when (mime) {
        null -> null
        "audio/flac" -> "FLAC"; "audio/opus" -> "Opus"; "audio/vorbis" -> "Vorbis"; "audio/mpeg" -> "MP3"
        "audio/mp4a-latm" -> "AAC"; "audio/alac" -> "ALAC"; "audio/raw" -> "PCM"
        else -> mime.removePrefix("audio/")
    }

    /**
     * Whether the player's current audio format ([playerMime]) is the current item's ([itemMime], what that item's own
     * extractor reported). Near a gapless transition the player already reports the successor's; before the item's
     * extractor answered nothing is known for it.
     */
    fun isItemsFormat(itemMime: String?, playerMime: String?): Boolean = itemMime != null && playerMime == itemMime

    /** True when this is an Opus transcode; decoded codec evidence beats the source/filename (a server may ignore format=opus). */
    fun isOpusTranscode(input: AudioDetailsInput): Boolean {
        val codec = codecName(input.engine?.codecMime)
        return input.source?.transcodeFormat != null && (codec == null || codec == "Opus")
    }

    /**
     * Bitrate in kbps: the decoder's value, else 128 for an Opus transcode (Ogg Opus reports none, streamed or cached), else the
     * server's own bitRate for the song (FLAC and Ogg Opus originals report none either; PF-6). The server's value describes the
     * original, so a transcode never uses it. A missing or zero server value is no value.
     */
    fun bitrateKbps(input: AudioDetailsInput): Int? {
        input.engine?.bitrate?.let { return (it + 500) / 1000 }
        // A server that ignored format=opus may have stored the original under .opus: only trust 128 for Opus.
        if (isOpusTranscode(input)) return 128
        return input.serverBitRateKbps?.takeIf { it > 0 }
    }

    // WAV and AIFF decode to raw PCM: the file type names them, .aif as AIFF, as Segno does ("WAV 16/44.1").
    private fun codec(input: AudioDetailsInput) = (codecName(input.engine?.codecMime)?.takeIf { it != "PCM" || input.serverSuffix == null }
        ?: if (input.source?.transcodeFormat != null) "Opus" else input.serverSuffix?.uppercase() ?: "Unknown")
        .let { if (it == "AIF") "AIFF" else it }

    /**
     * The one lossless rule ([CacheRules.LOSSLESS_SUFFIXES]) applied to the codec that plays (an Opus copy is lossy), plus
     * a bare PCM stream, which Segno counts as lossless too.
     */
    private fun isLossless(codec: String) = codec == "PCM" || codec.lowercase() in CacheRules.LOSSLESS_SUFFIXES

    /** kHz exactly as Segno writes it: 44100 → "44.1", 96000 → "96", 22050 → "22.05". */
    private fun khz(hz: Int): String = java.math.BigDecimal(hz).movePointLeft(3).stripTrailingZeros().toPlainString()

    /**
     * A lossless file's values as Segno's album `audioFormat` gives them: [bits, kHz] with both known, [kHz] with the
     * rate alone, else none. The server's values, never the decoder's.
     */
    private fun losslessValues(input: AudioDetailsInput): Pair<Int?, String>? {
        val hz = input.sampleRateHz?.takeIf { it > 0 } ?: return null
        return input.bitDepth?.takeIf { it > 0 } to khz(hz)
    }

    /**
     * The file that plays, in Segno's album `audioFormat` form (replacing NP-2's codec plus kbps for every
     * format): lossless as codec, bit depth and kHz ("FLAC 24/96", "WAV 16/44.1"; "FLAC 44.1 kHz" without a depth), lossy
     * as codec and kbps ("MP3 320", "Opus 128": a transcode is the copy, never the original). Just the codec when those
     * values are unknown.
     */
    fun playingFormat(input: AudioDetailsInput): String {
        val codec = codec(input)
        if (isLossless(codec)) return losslessValues(input)?.let { (bits, khz) -> if (bits != null) "$codec $bits/$khz" else "$codec $khz kHz" } ?: codec
        return listOfNotNull(codec, bitrateKbps(input)?.toString()).joinToString(" ")
    }

    /** Whether the chip's cloud shows: the song plays from a stream, not from a file on the phone. */
    fun streams(input: AudioDetailsInput): Boolean = input.source is TrackSource.Remote

    /** What TalkBack reads for the chip: "FLAC, 24 bit, 96 kilohertz", "Opus, 128 kilobits per second, streaming". */
    fun playingFormatSpoken(input: AudioDetailsInput): String {
        val codec = codec(input)
        val values = if (isLossless(codec)) losslessValues(input)?.let { (bits, khz) -> listOfNotNull(bits?.let { "$it bit" }, "$khz kilohertz") }
            else bitrateKbps(input)?.let { listOf("$it kilobits per second") }
        return (listOf(codec) + values.orEmpty() + listOfNotNull("streaming".takeIf { streams(input) })).joinToString(", ")
    }
}

/** Process-wide read access for the UI: the playback service lives in the same process as the screens. */
object AudioDetailsHub {
    @Volatile var provider: (() -> AudioDetailsInput?)? = null
    /** Main thread only (the engine's player is main-thread bound). */
    fun snapshot(): AudioDetailsInput? = provider?.invoke()
}
