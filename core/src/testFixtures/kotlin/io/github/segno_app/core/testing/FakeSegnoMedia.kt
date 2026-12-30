package io.github.segno_app.core.testing

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.HttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer

/**
 * ADR-015 §10: the media half of the fake Segno ([FakeSegnoServer.segnoMedia]):
 * `GET /songs/{id}/stream` (§6.1–6.3) and `/download` (§6.4) from the synthetic bytes, and the `features` it lists.
 *
 * - `format=original`: the synthetic FLAC (or the synthetic Opus for [opusOriginals]), `Range` and `If-Range`,
 *   `ETag: "<contentHash>"` (SHA-256 of the bytes), the `Segno-*` headers of §6.2.
 * - `format=opus`: the synthetic Opus. Complete (exact length, `Range`) unless the song is in [partialOpus]: then the
 *   stream is `partial` (chunked, no length, no `Accept-Ranges`) and a `Range` other than `bytes=0-` answers `503` +
 *   `Retry-After`, after which that transcode counts as complete (the wait was what it asked for). An Opus original
 *   ([opusOriginals]) is passed through as `Segno-Transcode-State: original` with its own `ETag` when `offsetMs` is 0
 *   (Segno `media.go`). `offsetMs` > 0 is a `partial`, `no-store` stream. On `/download` the first Opus request of a song
 *   answers `202` + `Retry-After` + `{"state":"preparing"}` while [prepareOpusDownloads].
 * - Without `transcode` in [features] a `format=opus` request is `404`; without `downloads` every `/download` is `404`
 *   (§2.6: a feature that is not listed answers `404`).
 *
 * Synthetic values only.
 */
class FakeSegnoMedia {
    /** §3.6 `features` the fake lists besides the library ones (`transcode` also lists `transcode.formats: ["opus"]`). */
    @Volatile var features: Set<String> = DEFAULT_FEATURES
    /** Songs whose Opus transcode is still being produced (§6.3); a ranged request moves one out (after its `503`). */
    val partialOpus: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Songs whose original is Opus at ≤ 128 kbit/s (Segno passes it through for an Opus request without an offset). */
    @Volatile var opusOriginals: Set<String> = emptySet()
    /** `/download?format=opus` answers `202` the first time per song (the server prepares it). */
    @Volatile var prepareOpusDownloads: Boolean = true
    private val prepared = ConcurrentHashMap.newKeySet<String>()
    /** Above 0: `/stream` and `/download` bodies arrive at this many bytes per 100 ms (DL-1: a download still running). */
    @Volatile var throttleBytes: Long = 0
    /** Seconds in every `Retry-After` the fake sends. */
    @Volatile var retryAfterSeconds: Int = 1
    /** The next this-many stream requests answer `503` + `Retry-After` (every transcode slot busy, §6.3). */
    val busyStreams = AtomicInteger(0)
    /** The original of a song outside the synthetic library: its bytes and Content-Type. */
    @Volatile var originalOverrides: Map<String, Pair<ByteArray, String>> = emptyMap()
    /** The synthetic album whose index rows hold the [originalOverrides] songs (null: the first album). */
    @Volatile var overrideAlbum: String? = null
    /** Songs whose media answer is `403 forbidden` (a valid token that may not read this song). */
    @Volatile var forbidden: Set<String> = emptySet()
    /** Songs answered `404` for `format=opus` (a server that lists `transcode` but fails this song). */
    @Volatile var missingOpus: Set<String> = emptySet()
    /** Songs whose next media answer has one byte changed in its body (the `ETag` stays): a damaged copy. Used once each. */
    val corruptOnce: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Songs whose next media answer is cut in the middle of the body (the connection drops). Used once each. */
    val cutOnce: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // ---- the library changes a device run makes, and covers and ReplayGain ----

    /** §4.4 songs the admin hid: out of the snapshot and their album's counts, `404` on stream and download. */
    val hidden: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Albums removed by a scan, with their songs (§4.4: deleted in the feed; back with the same ids). */
    val deletedAlbums: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Songs whose file was replaced: the new original bytes (a new `contentHash` and `ETag`). */
    val replaced: MutableMap<String, ByteArray> = ConcurrentHashMap()
    /** §3.6 `covers.sizes` (also each object's `cover.sizes`); `/covers` answers only these and `original`. */
    @Volatile var coverSizes: List<Int> = DEFAULT_COVER_SIZES
    /** §4.5 `replayGain` JSON per song id (default: every member null). */
    @Volatile var replayGain: Map<String, String> = emptyMap()
    /**
     * BP-CONN-28 (Recently Played): a synthetic album's `lastStartedAt` (ISO time; also its `lastPlayedAt`, `playCount` 1);
     * others were never started.
     */
    @Volatile var albumsStartedAt: Map<String, String> = emptyMap()
    /** A synthetic album's `userRating` until a §5.5 write changes it (others are unrated): a seed for Best New checks from the index. */
    @Volatile var albumRatings: Map<String, Int> = emptyMap()
    /** A synthetic song's `disc` (default 1); [discTitles] titles those discs (§4.4 `discs`, §4.5 `discSubtitle`). */
    @Volatile var songDiscs: Map<String, Int> = emptyMap()
    @Volatile var discTitles: Map<Int, String> = emptyMap()
    /** Covers outside the synthetic albums by cover id (`cv_…`), JPEG bytes answered at any offered size. */
    @Volatile var coverOverrides: Map<String, ByteArray> = emptyMap()
    /** §6.7 `accent` per album id as `#RRGGBB` (kind `chromatic`); other albums answer `accent: null`. */
    @Volatile var accents: Map<String, String> = emptyMap()
    /** §4.3 `genres` per artist id (default `[]`). */
    @Volatile var artistGenres: Map<String, List<String>> = emptyMap()
    /** §6.7 `accent` per artist id as `#RRGGBB` (kind `chromatic`); such an artist also gets the cover `cv_<id>`. */
    @Volatile var artistAccents: Map<String, String> = emptyMap()
    /** The §6.7 `kind` of an [accents] entry per album id (default `chromatic`). */
    @Volatile var accentKinds: Map<String, String> = emptyMap()
    /** §6.6: the 808-byte blob per song id that `POST /batch/waveforms` answers; every other asked song is `missing`. */
    @Volatile var waveforms: Map<String, ByteArray> = emptyMap()
    /** The `songIds` of every `POST /batch/waveforms`, in order. */
    val waveformRequests = CopyOnWriteArrayList<List<String>>()
    /** Cover ids whose `/covers` answer is `500` (recorded in [coverRequests] first). */
    @Volatile var failingCovers: Set<String> = emptySet()
    /** Every `/covers/{coverId}` request's `size=` as "<coverId>?size=<size>", in order. */
    val coverRequests = CopyOnWriteArrayList<String>()
    /** Set by the fake's library half: a song or album changed, so it logs the feed change (`"song"`/`"album"`, id). */
    @Volatile internal var onChange: (type: String, id: String) -> Unit = { _, _ -> }

    /** §4.4 hide: a feed `delete` of the song, and its album's upsert with the new `songCount`/`durationMs`. */
    fun hideSong(id: String) { hidden += id; onChange("song", id) }
    /** Shown again with the same id: a feed `upsert` of the song and its album. */
    fun showSong(id: String) { hidden -= id; onChange("song", id) }
    /** The file is replaced in place: new bytes (the original plus a synthetic tail), a new hash, a feed `upsert`. */
    fun replaceFile(id: String) {
        val track = SyntheticLibrary.albums.flatMap { it.tracks }.first { it.id == id }
        replaced[id] = originalBytes(track) + "synthetic replacement ${replaced.size + 1}".toByteArray()
        onChange("song", id)
    }
    /** A scan removed the album (feed `delete`s of its songs and the album). */
    fun deleteAlbum(id: String) { deletedAlbums += id; onChange("album", id) }
    /** The album's files came back within 30 days: the same ids, feed `upsert`s. */
    fun restoreAlbum(id: String) { deletedAlbums -= id; onChange("album", id) }

    // ---- ADR-015 §10: `POST /plays` (§9.2) ----

    /** One play as the fake received it (timestamps as sent, RFC 3339). */
    data class Play(val playId: String, val songId: String, val clientPlayedAt: String, val playedMs: Long, val queueId: String?)
    /** Every play of every `POST /plays` that answered `200`, in arrival order (replays included: see [playUploads]). */
    val plays = CopyOnWriteArrayList<Play>()
    /** Each answered upload: its play ids, and how many were accepted and duplicates. */
    data class PlayUpload(val playIds: List<String>, val accepted: Int, val duplicates: Int, val rejected: Int)
    val playUploads = CopyOnWriteArrayList<PlayUpload>()
    /** Non-null: every `POST /plays` answers this status (`503 unavailable`, `429`, …) without recording anything. */
    @Volatile var playsStatus: Int? = null
    /** Non-null: an upload with more plays than this answers `413 payload_too_large`. */
    @Volatile var playsTooLargeAbove: Int? = null
    /** Non-null: `GET /server` publishes `limits.playsPerUpload`. */
    @Volatile var playsPerUpload: Int? = null
    private val playIds = ConcurrentHashMap.newKeySet<String>()

    /** Accepted for a new id of a known song, a duplicate for an id seen before, `unknown_song` otherwise. */
    internal fun recordPlays(items: List<Play>): String = synchronized(playIds) {
        var accepted = 0; var duplicates = 0
        val rejected = mutableListOf<String>()
        val acknowledged = mutableListOf<String>()
        for (play in items) {
            when {
                play.playId.isEmpty() -> rejected += """{"playId":"","code":"invalid"}"""
                play.playId in playIds -> { duplicates++; acknowledged += play.playId }
                !knownSong(play.songId) -> rejected += """{"playId":"${play.playId}","code":"unknown_song"}"""
                else -> { playIds += play.playId; accepted++; acknowledged += play.playId }
            }
        }
        plays += items
        playUploads += PlayUpload(items.map { it.playId }, accepted, duplicates, rejected.size)
        """{"accepted":[${acknowledged.joinToString(",") { kotlinx.serialization.json.JsonPrimitive(it).toString() }}]}"""
    }

    /** Plays accepted so far (each id once). */
    val acceptedPlayIds: Set<String> get() = playIds.toSet()

    /** Songs the plays upload accepts besides the synthetic library, [originalOverrides] and [generatedSongs]. */
    @Volatile var extraSongs: Set<String> = emptySet()
    private fun knownSong(id: String) = id in originalOverrides || id in extraSongs || generatedSongs.any { it.id == id } || stationOnly(id) ||
        SyntheticLibrary.albums.any { album -> album.tracks.any { it.id == id } }

    /**
     * Songs of generated albums ([FakeSegnoServer.albumList] with `listsInIndex`) in the Segno
     * half: an index row each (title "Track <albumId>.<n>", the album's `cv_<albumId>` cover), streaming the synthetic
     * `track-1` original under their own id.
     */
    data class GeneratedSong(val id: String, val albumId: String, val track: Int)
    @Volatile var generatedSongs: List<GeneratedSong> = emptyList()
    internal fun generated(id: String): GeneratedSong? = generatedSongs.firstOrNull { it.id == id }

    /** Whether [songId] is in the library clients see now (not hidden, its album not removed). */
    fun visible(songId: String): Boolean = songId !in hidden &&
        // A song outside the synthetic albums (an override, a generated song) has no album to be removed with; a null key
        // would throw in the concurrent set.
        SyntheticLibrary.albums.firstOrNull { album -> album.tracks.any { it.id == songId } }?.id.let { it == null || it !in deletedAlbums }

    /** One media request as the server saw it. [authorization] is only whether a bearer came, never its value. */
    data class Request(
        val kind: String, val songId: String, val format: String?, val maxBitrate: String?, val offsetMs: String?,
        val range: String?, val ifRange: String?, val authorization: Boolean, val url: String,
    )
    val requests = CopyOnWriteArrayList<Request>()

    /**
     * §10.1: the albums `POST /autodj/{station}/next` hands out, in this order, each once and never one the request
     * excludes; used up: `404 nothing_to_play`. Without `autodj` in [features], or for an unknown station, `404 not_found`.
     */
    @Volatile var stationAlbums: List<String> = DEFAULT_STATION_ALBUMS
    /**
     * A pool per station (§10.1 "one album at a time" per station); a station without an entry draws from
     * [stationAlbums]. `emptyList()` makes that station answer `nothing_to_play` (an empty Unrated).
     */
    @Volatile var stationPools: Map<String, List<String>> = emptyMap()
    /**
     * Albums outside the index that `next` may serve when a pool names them ([SyntheticLibrary.stationOnlyAlbum]);
     * their songs stream the first signal and count as known plays.
     */
    @Volatile var stationOnlyAlbums: List<SyntheticLibrary.Album> = emptyList()
    private fun stationOnly(songId: String) = stationOnlyAlbums.any { album -> album.tracks.any { it.id == songId } }
    /** The albums each station has served (each once per station). */
    internal val stationServed = ConcurrentHashMap<String, MutableSet<String>>()
    internal fun pool(station: String): List<String> = stationPools[station] ?: stationAlbums
    /**
     * One `next` request: the station in the path, the body's `exclude` (null: none sent), the raw body and the
     * body's `skipped` (null: none sent).
     */
    data class StationRequest(val station: String, val exclude: List<String>?, val body: String, val skipped: String? = null)
    val stationRequests = CopyOnWriteArrayList<StationRequest>()
    /** The `autodj` version `GET /server` lists (§3.6); below 3 there are no dislike endpoints (`404 not_found`). */
    @Volatile var autodjLevel: Int = 5
    /** §10.1: the stations `GET /autodj/stations` lists, in this order (`albumCount` is computed from the pool). */
    @Volatile var stations: List<Station> = DEFAULT_STATIONS
    data class Station(val id: String, val name: String, val summary: String, val icon: String?)
    /** §10.1: the albums disliked per station; a disliked album is never served on that station. */
    val dislikes = ConcurrentHashMap<String, MutableSet<String>>()
    /** One `PUT` or `DELETE /autodj/{station}/dislikes/{album}`, as the fake saw it (also refused ones). */
    data class DislikeRequest(val method: String, val station: String, val album: String)
    val dislikeRequests = CopyOnWriteArrayList<DislikeRequest>()
    /** Every authenticated `/api/v1` request the fake saw, as "METHOD path" (to check for `/queues` and `/autodj/`). */
    val apiRequests = CopyOnWriteArrayList<String>()

    fun reset() {
        partialOpus.clear(); prepared.clear(); busyStreams.set(0); corruptOnce.clear(); cutOnce.clear(); requests.clear()
        features = DEFAULT_FEATURES; opusOriginals = emptySet(); missingOpus = emptySet(); forbidden = emptySet()
        prepareOpusDownloads = true; retryAfterSeconds = 1
        hidden.clear(); deletedAlbums.clear(); replaced.clear(); coverRequests.clear(); coverSizes = DEFAULT_COVER_SIZES; replayGain = emptyMap(); albumsStartedAt = emptyMap(); albumRatings = emptyMap(); coverOverrides = emptyMap(); accents = emptyMap(); failingCovers = emptySet()
        waveforms = emptyMap(); waveformRequests.clear(); artistGenres = emptyMap(); artistAccents = emptyMap(); accentKinds = emptyMap()
        resumePoints.clear()
        stationAlbums = DEFAULT_STATION_ALBUMS; stationServed.clear(); stationRequests.clear(); apiRequests.clear()
        stationPools = emptyMap(); autodjLevel = 5; stations = DEFAULT_STATIONS; dislikes.clear(); dislikeRequests.clear(); stationOnlyAlbums = emptyList()
        plays.clear(); playUploads.clear(); playIds.clear(); playsStatus = null; playsTooLargeAbove = null; playsPerUpload = null; extraSongs = emptySet(); generatedSongs = emptyList(); overrideAlbum = null
    }

    /** §6.6 `POST /batch/waveforms` `{songIds}`: [waveforms] as base64 items, the rest `missing`; `404` without the feature. */
    internal fun waveformBatch(body: String): MockResponse {
        if ("waveforms" !in features) return MockResponse().setResponseCode(404)
        val ids = Regex("\"([^\"]+)\"").findAll(body.substringAfter("[").substringBefore("]")).map { it.groupValues[1] }.toList()
        waveformRequests += ids
        val known = waveforms
        val items = ids.filter { it in known }.joinToString(",") { id ->
            "\"$id\":{\"etag\":\"\\\"w-$id\\\"\",\"data\":\"${java.util.Base64.getEncoder().encodeToString(known.getValue(id))}\"}"
        }
        val missing = ids.filterNot { it in known }.joinToString(",") { "\"$it\"" }
        return MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json")
            .setBody("{\"items\":{$items},\"pending\":[],\"missing\":[$missing]}")
    }

    // ---- BP-CONN-28 (§5.1, §8): the caller's album resume points, as the feed's `resume` items ----

    /** One album's resume point as the fake keeps it. */
    data class ResumeEntry(val songId: String, val index: Int, val positionMs: Long, val updatedAtMs: Long)
    /** The album resume points (album id → point). A run seeds them before the snapshot (Segno writes them, Segno Connect §2.15). */
    val resumePoints: MutableMap<String, ResumeEntry> = ConcurrentHashMap()

    /** The snapshot's `resume` items (after the userdata, §5.1): one per seeded point on a visible album. */
    internal fun resumeItems(): List<String> = resumePoints.entries.sortedBy { it.key }.mapNotNull { (id, point) ->
        val album = SyntheticLibrary.albums.firstOrNull { it.id == id }?.takeIf { id !in deletedAlbums } ?: return@mapNotNull null
        val duration = album.tracks.firstOrNull { it.id == point.songId }?.let { it.sourceFrames * 1000L / 44_100 } ?: 0
        val at = java.time.Instant.ofEpochMilli(point.updatedAtMs).toString()
        """{"op":"upsert","type":"resume","id":"album:$id","data":{"kind":"album","targetId":"$id","songId":"${point.songId}",""" +
            """"index":${point.index},"positionMs":${point.positionMs},"songDurationMs":$duration,"updatedAt":"$at"}}"""
    }

    /** The `features` members and blocks of `GET /server` for these media features (merged into the fake's answer). */
    internal fun serverFeatures(): String = features.joinToString("") { ""","$it":${if (it == "autodj") autodjLevel else 1}""" }
    internal fun serverBlocks(): String = (if ("transcode" in features)
        ""","transcode":{"formats":["opus"],"opusBitrates":[64000,96000,128000,160000,192000]}""" else "") +
        (if ("covers" in features) ""","covers":{"sizes":[${coverSizes.joinToString(",")}],"formats":["image/jpeg","image/webp"]}""" else "")

    /** The original's bytes: the synthetic FLAC, or the synthetic Opus for [opusOriginals]; a [replaced] file. */
    fun originalBytes(track: SyntheticLibrary.Track): ByteArray =
        replaced[track.id] ?: track.bytes(if (track.id in opusOriginals) "opus" else "raw")

    /** §4.5 `file.contentHash`: SHA-256 of [originalBytes], lower hex. */
    fun contentHash(track: SyntheticLibrary.Track): String =
        MessageDigest.getInstance("SHA-256").digest(originalBytes(track)).joinToString("") { "%02x".format(it) }

    /** `songs/{id}/stream` or `songs/{id}/download` (the path after `/api/v1/`), already authenticated. */
    internal fun answer(path: String, url: HttpUrl, request: RecordedRequest): MockResponse {
        val parts = path.split('/')
        val kind = parts.getOrNull(2)
        val id = url.pathSegments.getOrNull(3) ?: return problem(404, "not_found")
        if (id in forbidden) return problem(403, "forbidden")
        if (!visible(id)) return problem(404, "not_found")
        // An override is served as it is for every format (a Segno original that needs no transcode, `Segno-Transcode-State:
        // original`): a metered emulator asks Opus for a lossless entry (Bat2/Bat3 on the test roles).
        originalOverrides[id]?.let { (bytes, type) ->
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            return ranged(request, bytes, type, "\"$hash\"", "original", id, kind == "download")
        }
        val track = SyntheticLibrary.albums.flatMap { it.tracks }.firstOrNull { it.id == (if (generated(id) != null || stationOnly(id)) "track-1" else id) }
            ?: return problem(404, "not_found")
        val format = url.queryParameter("format") ?: "original"
        val offsetMs = url.queryParameter("offsetMs")?.toLongOrNull() ?: 0L
        val download = kind == "download"
        if (download && "downloads" !in features) return problem(404, "not_found")
        if (format == "opus" && ("transcode" !in features || id in missingOpus)) return problem(404, "not_found")
        if (format != "opus" && format != "original") return problem(400, "invalid_request")
        if (!download && busyStreams.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) return unavailable()
        val passThrough = format == "opus" && id in opusOriginals && offsetMs == 0L
        if (format == "original" || passThrough) {
            return ranged(request, originalBytes(track), contentType(id), "\"${contentHash(track)}\"", "original", id, download)
        }
        // Opus transcode.
        val bytes = track.bytes("opus")
        val key = "tk-$id-opus128-$offsetMs"
        if (download) {
            if (prepareOpusDownloads && prepared.add(id)) {
                return MockResponse().setResponseCode(202).setHeader("Retry-After", retryAfterSeconds.toString())
                    .setHeader("Content-Type", "application/json").setBody("""{"state":"preparing","progress":0.4}""")
            }
            return ranged(request, bytes, "audio/ogg; codecs=opus", "\"$key\"", "complete", id, true, key)
        }
        if (offsetMs > 0) return partial(bytes, key, id).setHeader("Cache-Control", "no-store")
        if (id in partialOpus) {
            val range = request.getHeader("Range")
            if (range != null && range != "bytes=0-") { partialOpus.remove(id); return unavailable() }
            return partial(bytes, key, id)
        }
        return ranged(request, bytes, "audio/ogg; codecs=opus", "\"$key\"", "complete", id, false, key)
    }

    internal fun record(path: String, url: HttpUrl, request: RecordedRequest) {
        requests += Request(path.split('/').getOrNull(2).orEmpty(), url.pathSegments.getOrNull(3).orEmpty(),
            url.queryParameter("format"), url.queryParameter("maxBitrate"), url.queryParameter("offsetMs"),
            request.getHeader("Range"), request.getHeader("If-Range"), request.getHeader("Authorization") != null, url.toString())
    }

    private fun contentType(id: String) = if (id in opusOriginals) "audio/ogg; codecs=opus" else "audio/flac"

    private fun body(id: String, bytes: ByteArray): ByteArray =
        if (corruptOnce.remove(id) && bytes.isNotEmpty()) bytes.copyOf().also { it[it.size / 4] = (it[it.size / 4] + 1).toByte() } else bytes

    private fun headers(response: MockResponse, id: String, state: String, type: String, total: Long?, key: String?): MockResponse {
        val track = SyntheticLibrary.albums.flatMap { it.tracks }.firstOrNull { it.id == id }
        response.setHeader("Content-Type", type)
            .setHeader("Segno-Audio-Codec", if (type.startsWith("audio/ogg")) "opus" else "flac")
        track?.let { response.setHeader("Segno-Duration-Ms", (it.sourceFrames * 1000L / 44_100).toString()) }
        response
            .setHeader("Segno-Transcode-State", state)
            .setHeader("Cache-Control", "private, no-cache")
        if (total != null) response.setHeader("Segno-Total-Length", total.toString())
        if (key != null) response.setHeader("Segno-Transcode-Key", key)
        return response
    }

    /** A complete resource: `Range` (`206`), `If-Range` against [etag] (a different one gets the whole file), exact length. */
    private fun ranged(request: RecordedRequest, bytes: ByteArray, type: String, etag: String, state: String, id: String,
        download: Boolean, key: String? = null): MockResponse {
        val ifRange = request.getHeader("If-Range")
        val range = request.getHeader("Range")?.takeIf { ifRange == null || ifRange == etag }
        val sent = body(id, bytes)
        val response = if (range == null) MockResponse().setBody(Buffer().write(sent)) else {
            val match = Regex("bytes=(\\d+)-(\\d*)").matchEntire(range)
            val start = match?.groupValues?.get(1)?.toLongOrNull() ?: -1
            val end = match?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.toLongOrNull()?.coerceAtMost(bytes.lastIndex.toLong()) ?: bytes.lastIndex.toLong()
            if (start !in 0..bytes.lastIndex.toLong() || end < start) {
                return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${bytes.size}")
            }
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $start-$end/${bytes.size}")
                .setBody(Buffer().write(sent.copyOfRange(start.toInt(), end.toInt() + 1)))
        }
        response.setHeader("Accept-Ranges", "bytes").setHeader("ETag", etag)
        if (download) response.setHeader("Content-Disposition", "attachment")
        if (cutOnce.remove(id)) response.setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        return headers(response, id, state, type, bytes.size.toLong(), key)
    }

    /** §6.3 a transcode being produced: `200`, chunked, no length, no `Accept-Ranges`. */
    private fun partial(bytes: ByteArray, key: String, id: String): MockResponse =
        headers(MockResponse().setChunkedBody(Buffer().write(body(id, bytes)), 1024), id, "partial", "audio/ogg; codecs=opus", null, key)

    private fun unavailable() = problem(503, "unavailable").setHeader("Retry-After", retryAfterSeconds.toString())

    companion object {
        /** The new Segno's renditions, the fake's default. */
        val NEW_COVER_SIZES = listOf(192, 472, 1440)
        /** Today's Segno renditions (`covers.go`), to switch to: small then gets 288. */
        val OLD_COVER_SIZES = listOf(64, 128, 288, 472, 1024, 1440)
        private val DEFAULT_COVER_SIZES = NEW_COVER_SIZES
        /** `accents` and `waveforms` too (§6.6, §6.7); the fake's accents and waveforms are only those a run sets. */
        private val DEFAULT_FEATURES = setOf("transcode", "downloads", "plays", "covers", "accents", "waveforms", "resume", "autodj")
        /** The Liked station's albums by default: both synthetic albums, album-1 first. */
        private val DEFAULT_STATION_ALBUMS = listOf("album-1", "album-2")
        /** §10.1's four built-in stations (ids, names, icons as in the example; summaries synthetic). */
        private val DEFAULT_STATIONS = listOf(
            Station("unlistened", "Unrated", "Albums without a rating", "sparkle"),
            Station("liked", "Liked", "Albums rated 3 to 5 stars", "heart"),
            Station("calm", "Calm", "Rated albums without harsh tags", "leaf"),
            Station("energy", "Energy", "Albums rated 4 or 5 stars", "bolt"),
        )
    }

    private fun problem(status: Int, code: String) = MockResponse().setResponseCode(status)
        .setHeader("Content-Type", "application/problem+json")
        .setBody("""{"type":"urn:segno:problem:$code","title":"Synthetic","status":$status,"code":"$code"}""")
}
