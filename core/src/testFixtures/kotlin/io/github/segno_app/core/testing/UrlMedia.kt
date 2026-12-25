package io.github.segno_app.core.testing

import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.playback.TrackSource
import io.github.segno_app.core.segno.MediaFeatures
import io.github.segno_app.core.segno.MediaRequest
import io.github.segno_app.core.segno.MediaRequests
import java.security.MessageDigest

/**
 * A [MediaRequests] seam from a plain URL rule, for the older playback and cache tests whose fixtures are
 * [FakeSegnoServer.streamUrl] (aliases, overrides, throttling, offset streams). What they test (retries, the
 * window, room, gapless, offsets) does not depend on the server's URL shape; Segno's own media rules are tested against
 * [FakeSegnoMedia]. [url] gets the song, the format and `offsetMs`; downloads ask the same rule without an offset.
 */
class UrlMedia(
    @Volatile var known: MediaFeatures? = EVERYTHING,
    /** `idx_songs.contentHash` stand-in (null: the song has none, so nothing is downloaded). */
    private val hash: (String) -> String? = { null },
    private val url: (TrackSource.Remote) -> String,
) : MediaRequests {
    @Volatile var unauthorizedCalls = 0
    override fun stream(source: TrackSource.Remote) = MediaRequest(url(source), emptyMap())
    override fun download(songId: String, format: StreamFormat) = MediaRequest(url(TrackSource.Remote(songId, format)) + DOWNLOAD, emptyMap())
    override fun features() = known
    override fun contentHash(songId: String) = hash(songId)
    override fun unauthorized() { unauthorizedCalls++ }

    companion object {
        /** Marks a download on [FakeSegnoServer.streamUrl]: an Opus download then has its exact length (§6.4). */
        const val DOWNLOAD = "&download=1"
        val EVERYTHING = MediaFeatures(mapOf("transcode" to 1, "downloads" to 1, "plays" to 1, "covers" to 1), listOf("opus"))
        /** Original only: no `transcode` listed (Opus is never asked). */
        val ORIGINAL_ONLY = MediaFeatures(mapOf("downloads" to 1, "plays" to 1, "covers" to 1))

        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /**
         * [server]'s stream endpoint (`&offsetMs=` on an offset Opus stream, see [FakeSegnoServer.offsetStreams]). The
         * hash is the SHA-256 of what it serves as the original (an override's bytes, an alias's or `pl-` song's track), or
     * a placeholder for a song the fake does not have (an index row whose file the server lacks: it answers `404`).
         * [asked] sees every request before it goes out.
         */
        fun of(server: FakeSegnoServer, known: MediaFeatures? = EVERYTHING,
            asked: (TrackSource.Remote) -> Unit = {}): UrlMedia = UrlMedia(known, { id -> server.originalHash(id) ?: "0".repeat(64) }) { source ->
            asked(source)
            server.streamUrl + "?id=${source.songId}&format=" +
                (if (source.format == StreamFormat.RAW) "raw" else "opus") + (if (source.offsetMs > 0) "&offsetMs=${source.offsetMs}" else "")
        }
    }
}

/** The SHA-256 of what [FakeSegnoServer]'s stream endpoint serves as [songId]'s original. */
fun FakeSegnoServer.originalHash(songId: String): String? {
    val bytes = streamOverrides[songId]?.first ?: SyntheticLibrary.albums.flatMap { it.tracks }
        .find { it.id == (streamAliases[songId] ?: if (songId.startsWith("pl-")) "track-1" else songId) }?.bytes("raw") ?: return null
    return UrlMedia.sha256(bytes)
}
