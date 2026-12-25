package io.github.segno_app.core.segno

import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

/**
 * A scripted Segno for the sync engine (§5.1), on MockWebServer. Feed pages are keyed by the request's
 * cursor ("" = no cursor). Contract-shaped JSON (§4.5) with synthetic ids only.
 */
class FakeSegnoFeed : Closeable {
    init { Logger.getLogger(MockWebServer::class.java.name).level = Level.OFF }

    /** `GET /library/changes` answers by cursor ("" for the cursor-less request). A missing key answers 500. */
    val pages = ConcurrentHashMap<String, () -> MockResponse>()
    @Volatile var generation = "g_1"
    @Volatile var counts = """{"artists":0,"albums":0,"songs":0,"playlists":0}"""
    /** Other authenticated answers by encoded path (`/api/v1/search`, `/api/v1/artists/ar_1`, …). */
    val routes = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    /** Runs before a feed answer (may block: a slow page, or a page that never comes). */
    @Volatile var beforeChanges: (cursor: String?) -> Unit = {}

    /** Every request, in order, as "METHOD path?query". */
    val log = CopyOnWriteArrayList<String>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val inFlight = AtomicInteger()
    /** The most feed requests that were in flight at once. */
    val maxConcurrentChanges = AtomicInteger()

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = answer(request)
        }
        start(InetAddress.getByName("127.0.0.1"), 0)
    }
    val http: OkHttpClient = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
    val baseUrl: String = server.url("/").toString().trimEnd('/')
    fun client(): SegnoClient = SegnoClient(baseUrl, "synthetic-device-token", http)

    /** The feed requests' cursors in order (null: no cursor). */
    fun feedCursors(): List<String?> = requests.filter { it.requestUrl?.encodedPath == "/api/v1/library/changes" }
        .map { it.requestUrl?.queryParameter("cursor") }
    fun feedRequests(): List<RecordedRequest> = requests.filter { it.requestUrl?.encodedPath == "/api/v1/library/changes" }

    override fun close() = server.shutdown()

    private fun answer(request: RecordedRequest): MockResponse {
        requests += request
        val url = request.requestUrl ?: return problem(400, "invalid_request")
        log += "${request.method} ${url.encodedPath}${url.encodedQuery?.let { "?$it" }.orEmpty()}"
        if (request.getHeader("Authorization") != "Bearer synthetic-device-token") return problem(401, "unauthorized")
        return when (url.encodedPath) {
            "/api/v1/library" -> json("""{"generation":"$generation","counts":$counts,"lastScanAt":"2026-11-19T08:00:00.000Z",
                "scanning":false,"libraries":[{"id":"lib_1","name":"Music"}]}""")
            "/api/v1/library/changes" -> {
                val now = inFlight.incrementAndGet()
                maxConcurrentChanges.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                try {
                    val cursor = url.queryParameter("cursor")
                    beforeChanges(cursor)
                    pages[cursor.orEmpty()]?.invoke() ?: problem(500, "internal")
                } finally { inFlight.decrementAndGet() }
            }
            else -> routes[url.encodedPath]?.invoke(request) ?: problem(404, "not_found")
        }
    }

    companion object {
        fun json(body: String, etag: String? = null): MockResponse = MockResponse().setResponseCode(200)
            .setHeader("Content-Type", "application/json").setBody(body).apply { if (etag != null) setHeader("ETag", etag) }
        fun problem(status: Int, code: String): MockResponse = MockResponse().setResponseCode(status)
            .setHeader("Content-Type", "application/problem+json")
            .setBody("""{"type":"urn:segno:problem:$code","title":"Synthetic","status":$status,"code":"$code"}""")
        fun notModified(etag: String): MockResponse = MockResponse().setResponseCode(304).setHeader("ETag", etag)

        /** A §5.1 page; the ETag is the head cursor (§5.1 "Empty"). */
        fun page(phase: String, cursor: String, hasMore: Boolean, vararg changes: String): MockResponse =
            json("""{"phase":"$phase","changes":[${changes.joinToString(",")}],"cursor":"$cursor","hasMore":$hasMore}""",
                etag = "\"$cursor\"")

        private fun refs(ids: List<String>) = ids.joinToString(",") { """{"id":"$it","name":"Name $it"}""" }
        private fun cover(id: String?) = if (id == null) "null" else
            """{"id":"$id","etag":"\"e-$id\"","sizes":[64,288,472,1024,1440],"original":{"width":1400,"height":1400}}"""
        /** §6.7 version 2: a synthetic red palette (`raw` #C84A52). */
        fun accentJson(coverId: String) = palette(coverId, "#C84A52")
        /** A synthetic §6.7 version 2 object for [coverId]: [raw] for `raw` and `backdrop.color`, a fixed `text`. */
        fun palette(coverId: String, raw: String) =
            """{"algorithm":"segno-artwork-accent","version":2,"coverId":"$coverId","kind":"chromatic","color":"$raw","rgb":[0.78,0.29,0.32],""" +
                """"raw":"$raw","text":"#EC928B","onAccent":"#FFFFFF","washOpacity":0.16,"backdrop":{"color":"$raw","strength":1.0}}"""

        /** §4.5 `sortKey`/`letter` (segno 208d41a); left out when [sortKey] is null (an older server). */
        private fun order(sortKey: String?, letter: String?) =
            if (sortKey == null) "" else """"sortKey":"$sortKey","letter":"${letter ?: sortKey.take(1)}","""

        fun artist(id: String, name: String = "Artist $id", rating: Int = 0, playCount: Int = 0, sortKey: String? = null, letter: String? = null) =
            """{"op":"upsert","type":"artist","id":"$id","data":{"id":"$id","name":"$name","sortName":"$name",${order(sortKey, letter)}"genres":[],
               "albumCount":1,"songCount":1,"accent":null,"cover":null,"userRating":$rating,"starredAt":null,
               "playCount":$playCount,"lastPlayedAt":null,"updatedAt":"2026-11-01T00:00:00.000Z","futureMember":{"x":1}}}"""

        fun album(
            id: String, name: String = "Album $id", artists: List<String> = listOf("ar_1"), songCount: Int = 1,
            durationMs: Long = 180_000, coverId: String? = "cv_$id", accent: Boolean = true, rating: Int = 0, playCount: Int = 0,
            releaseDate: String = """{"year":2001,"month":3}""", sortKey: String? = null, letter: String? = null,
            releaseTypes: String = """["album"]""", compilation: Boolean = false, lastStartedAt: String? = null,
            releaseKey: String = "0a1b",
        ) = """{"op":"upsert","type":"album","id":"$id","data":{"id":"$id","name":"$name","sortName":"$name",${order(sortKey, letter)}"libraryId":"lib_1",
               "artistName":"${artists.joinToString(" & ") { "Name $it" }}","artists":[${refs(artists)}],"isCompilation":$compilation,
               "year":2001,"releaseDate":$releaseDate,"originalReleaseDate":null,"genres":[],"releaseTypes":$releaseTypes,"tags":[],
               "recordLabel":null,"catalogNumber":null,"songCount":$songCount,"durationMs":$durationMs,
               "discs":[{"disc":1,"title":null,"songCount":$songCount,"durationMs":$durationMs}],"replayGain":null,
               "cover":${cover(coverId)},"accent":${if (accent && coverId != null) accentJson(coverId) else "null"},
               "waveformsReady":0,"sizeBytes":1000,"createdAt":"2026-01-02T03:04:05.000Z","updatedAt":"2026-01-02T03:04:05.000Z",
               "userRating":$rating,"starredAt":null,"playCount":$playCount,"lastPlayedAt":null,
               "lastStartedAt":${lastStartedAt?.let { "\"$it\"" } ?: "null"},"listenCount":0,"releaseKey":"$releaseKey",
               "credit":[${artists.joinToString(""",{"text":" & "},""") { """{"text":"Name $it","artistId":"$it"}""" }}]}}"""

        fun song(
            id: String, albumId: String, track: Int, disc: Int = 1, title: String = "Song $id", artists: List<String> = listOf("ar_1"),
            contentHash: String = "hash-$id", rating: Int = 0, playCount: Int = 0, coverId: String = "cv_$albumId",
            /** The §4.5 `replayGain` object as JSON (members null when unknown, never omitted). */
            replayGain: String = """{"trackGainDb":null,"trackPeak":null,"albumGainDb":null,"albumPeak":null}""",
            suffix: String = "flac", bitRate: Int = 900_000,
        ) = """{"op":"upsert","type":"song","id":"$id","data":{"id":"$id","title":"$title","sortTitle":"$title","albumId":"$albumId",
               "albumName":"Album $albumId","artistName":"${artists.joinToString(" & ") { "Name $it" }}","artists":[${refs(artists)}],
               "albumArtistName":"Name ar_1","albumArtists":[${refs(listOf("ar_1"))}],"track":$track,"disc":$disc,
               "discSubtitle":null,"durationMs":180000,"sampleCount":null,"year":2001,"genres":[],"tags":[],
               "file":{"suffix":"$suffix","contentType":"audio/$suffix","codec":"$suffix","bitRate":$bitRate,"bitDepth":16,"sampleRate":44100,
                       "channels":2,"sizeBytes":1000,"contentHash":"$contentHash"},
               "replayGain":$replayGain,
               "cover":${cover(coverId)},"waveform":null,"createdAt":"2026-01-02T03:04:05.000Z",
               "updatedAt":"2026-01-02T03:04:05.000Z","userRating":$rating,"starredAt":null,"playCount":$playCount,
               "lastPlayedAt":null,"credit":[{"text":"Name ar_1","artistId":"ar_1"}]}}"""

        fun playlist(id: String, songIds: List<String>, version: Int = 1, name: String = "Playlist $id") =
            """{"op":"upsert","type":"playlist","id":"$id","data":{"id":"$id","name":"$name","comment":null,
               "owner":{"id":"u_1","name":"synthetic"},"public":false,"readOnly":false,"songCount":${songIds.size},
               "durationMs":${songIds.size * 180000},"cover":null,"accent":null,"version":$version,
               "createdAt":"2026-01-02T03:04:05.000Z","updatedAt":"2026-01-02T03:04:05.000Z","updatedBy":null,
               "songIds":[${songIds.joinToString(",") { "\"$it\"" }}]}}"""

        /** §5.1 userdata record; [id] is `song:<id>`, `album:<id>` or `artist:<id>`; [lastStartedAt] only for an album or artist. */
        fun userdata(id: String, rating: Int, playCount: Int, lastPlayedAt: String? = "2026-11-18T20:00:00.000Z",
            lastStartedAt: String? = null): String {
            fun text(value: String?) = value?.let { "\"$it\"" } ?: "null"
            val started = if (id.startsWith("song:")) "" else ",\"lastStartedAt\":${text(lastStartedAt)}"
            return """{"op":"upsert","type":"userdata","id":"$id","data":{"rating":$rating,"starredAt":null,"playCount":$playCount,
               "lastPlayedAt":${text(lastPlayedAt)}$started}}"""
        }

        /** §5.1 (BP-CONN-28): the caller's open point on an album, a `resume` item `album:<id>` (§8 point without `target`). */
        fun resume(albumId: String, songId: String, index: Int, positionMs: Long = 61_000,
            updatedAt: String = "2026-12-03T20:00:00.000Z") =
            """{"op":"upsert","type":"resume","id":"album:$albumId","data":{"kind":"album","targetId":"$albumId","songId":"$songId",
               "index":$index,"positionMs":$positionMs,"songDurationMs":180000,"heardMs":30000,"updatedAt":"$updatedAt"}}"""

        /**
         * A §4.5 Playlist object (a write answer or a `409`'s `current`). [songIds] null leaves the member out, as
         * the write answers do (`songIds` only in the feed and with `include=songs`); [updatedBy] is a device id.
         */
        fun playlistObject(
            id: String, name: String = "Playlist $id", version: Long = 1, songIds: List<String>? = null, songCount: Int = songIds?.size ?: 0,
            updatedBy: String? = null, readOnly: Boolean = false, comment: String? = null,
        ) = """{"id":"$id","name":"$name","comment":${comment?.let { "\"$it\"" } ?: "null"},"owner":{"id":"u_1","name":"synthetic"},
               "public":false,"readOnly":$readOnly,"songCount":$songCount,"durationMs":${songCount * 180000},"cover":null,
               "accent":null,"version":$version,"createdAt":"2026-01-02T03:04:05.000Z","updatedAt":"2026-11-20T10:00:00.000Z",
               "updatedBy":${updatedBy?.let { """{"deviceId":"$it","deviceName":"Synthetic $it"}""" } ?: "null"}""" +
            (songIds?.let { ids -> ""","songIds":[${ids.joinToString(",") { "\"$it\"" }}]""" } ?: "") + "}"

        /** A playlist upsert of the feed from [playlistObject] (with its `songIds`). */
        fun playlistUpsert(id: String, data: String) = """{"op":"upsert","type":"playlist","id":"$id","data":$data}"""

        /** §2.3: a `409 version_conflict` (or `412`) with the playlist as the server has it now. */
        fun conflict(current: String, status: Int = 409): MockResponse = MockResponse().setResponseCode(status)
            .setHeader("Content-Type", "application/problem+json")
            .setBody("""{"type":"urn:segno:problem:version_conflict","title":"The playlist changed since you read it",
                "status":$status,"code":"version_conflict","detail":"If-Match does not match.","instance":"/api/v1/playlists/x",
                "current":$current}""")

        fun delete(type: String, id: String) ="""{"op":"delete","type":"$type","id":"$id"}"""
        const val RESET = """{"op":"reset"}"""
    }
}
