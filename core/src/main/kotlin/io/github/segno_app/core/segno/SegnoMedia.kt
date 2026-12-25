package io.github.segno_app.core.segno

import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.playback.TrackSource

/**
 * ADR-015 §2: what the server offers for media, from `GET /server` (§3.6): the tool-dependent `features` (`transcode`,
 * `accents`), `transcode.formats`, `covers.sizes` and `covers.version`. Every other feature Segno always lists. No secret:
 * the saved session keeps it so a restored, unverified session knows it.
 */
data class MediaFeatures(val features: Map<String, Int> = emptyMap(), val transcodeFormats: List<String> = emptyList(),
    /** ADR-015 §6: `covers.sizes` of `GET /server` (§3.6); empty: only `size=original` is served. */
    val coverSizes: List<Int> = emptyList(),
    /** §3.6 `limits.waveformBatch`; null when unpublished or not known yet (the saved sign-in keeps it). */
    val waveformBatch: Int? = null,
    /** §6.5 `covers.version`: the renderer version (null: not published, or not known yet). */
    val coverVersion: String? = null) {
    /** `features.transcode` listed and `transcode.formats` contains `opus`. */
    val opus: Boolean get() = "transcode" in features && "opus" in transcodeFormats
    /** `features.accents` listed: the payloads' `accent` objects (§6.7) are used; without it every accent is the fallback. */
    val accents: Boolean get() = "accents" in features

    /** [wanted] (the network rule, [io.github.segno_app.core.cache.CacheFormatPolicy]) as this server can serve it: Opus only when [opus]. */
    fun streamFormat(wanted: StreamFormat): StreamFormat = if (wanted == StreamFormat.OPUS_128 && !opus) StreamFormat.RAW else wanted

    companion object {
        fun of(server: ServerInfo): MediaFeatures =
            MediaFeatures(server.features, server.transcode?.formats.orEmpty(), server.covers?.sizes.orEmpty(), server.limits?.waveformBatch,
                server.covers?.version?.takeIf { it.isNotBlank() })
    }
}

/**
 * ADR-015 §1: one media request: a credential-free [url] and the [headers] (`Authorization`, `Segno-Device`) that
 * go only on the HTTP request. Its text form names neither (the token and the server host never reach a log).
 */
class MediaRequest(val url: String, val headers: Map<String, String>) {
    override fun toString(): String = "MediaRequest"
}

/**
 * ADR-015 §1: the seam that replaces `RemoteStreamResolver` and `OfflineLibrary`'s `remote` lambda. `SegnoApp` sets
 * it from the current session; every call reads that session at the time of the call.
 */
interface MediaRequests {
    /** §6.1 the stream of [source] (its format and `offsetMs`). */
    fun stream(source: TrackSource.Remote): MediaRequest
    /** §6.4 the download of [songId] in [format] (never an offset). */
    fun download(songId: String, format: StreamFormat): MediaRequest
    /** The current session's known features (the saved ones until `GET /server` answered); null without a session. */
    fun features(): MediaFeatures?
    /** `idx_songs.contentHash` of [songId] now (IO, one row); null without an index row or without a hash. */
    fun contentHash(songId: String): String?
    /** A Segno `401` on a media request: the session goes to NeedsLogin (`SessionRepository.segnoUnauthorized`). */
    fun unauthorized()
    /** The server's file is not the index's (an `ETag` that is not the index hash): ask the library sync for a run. */
    fun indexStale() {}
}

/** §6.3, ADR-015 §2: the wait a `503` (or a download's `202`) asks for with `Retry-After` (seconds). */
object RetryAfter {
    /** A stream open never waits longer than this for one retry. */
    const val STREAM_CAP_MS = 10_000L

    /** [header] in ms, capped at [capMs]; null when absent or not a whole number of seconds. */
    fun delayMs(header: String?, capMs: Long = STREAM_CAP_MS): Long? {
        // Seconds only; an HTTP date counts as absent (Segno sends seconds, §6.3).
        val seconds = header?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return if (seconds >= capMs / 1_000) capMs else seconds * 1_000
    }
}

/**
 * ADR-015 §6, §6.5: the `size=` a cover request asks for: the smallest offered size at least [wanted], else the
 * largest offered, else `original` when the server offers no renditions ([offered] empty).
 */
object CoverRendition {
    const val ORIGINAL = "original"

    fun size(wanted: Int, offered: List<Int>): String =
        (offered.filter { it >= wanted }.minOrNull() ?: offered.maxOrNull())?.toString() ?: ORIGINAL
}

/**
 * The three cover size classes. Each asks for [CoverRendition.size] of its [wanted] edge from the sizes Segno offers.
 * Every call site names its class; there is no default.
 */
enum class CoverClass(val wanted: Int) {
    /** Every row, sheet, the mini player, Up next, queue rows and heads, the queue-list strip, search, playlists, avatars, mosaic cells. */
    SMALL(192),
    /** Home shelves, the Albums grid, the artist Timeline, Android Auto browse. */
    MEDIUM(472),
    /** Now Playing, the album header, the artist banner, the session cover (notification, lock screen, Auto Now Playing). */
    LARGE(1440);

    fun rendition(offered: List<Int>): String = CoverRendition.size(wanted, offered)

    companion object {
        /** The smallest class at least [edge] px (a host asking the artwork provider for its own size), else [LARGE]. */
        fun forEdge(edge: Int): CoverClass = entries.firstOrNull { it.wanted >= edge } ?: LARGE
    }
}
