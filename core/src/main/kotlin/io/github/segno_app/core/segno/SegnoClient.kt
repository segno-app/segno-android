package io.github.segno_app.core.segno

import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import io.github.segno_app.core.queues.Dated
import io.github.segno_app.core.queues.QueueWithSongs
import io.github.segno_app.core.queues.SegnoQueue

/**
 * The Segno API v1 client (`<serverUrl>/api/v1`). [token] is the device token (§2.1); null before login.
 * Authenticated calls send `Authorization: Bearer <token>` and `Segno-Device`; no credential ever goes in a URL.
 * Failures throw [SegnoError].
 */
class SegnoClient(
    val serverUrl: String,
    private val token: String?,
    private val http: OkHttpClient,
) {
    private val base = serverUrl.trimEnd('/') + "/api/v1"

    /**
     * LG-1: set when an http request was answered from https on the same host (RedirectGuard allows only that upgrade):
     * the https origin (with the server's path prefix), credential-free. Null otherwise.
     */
    @Volatile var upgradedServerUrl: String? = null
        private set

    /** §3.1 `POST /auth/login` (no auth). The password is only sent, never kept. */
    suspend fun login(username: String, password: String, device: DeviceInfo): LoginResponse {
        val body = json.encodeToString(LoginRequest.serializer(), LoginRequest(username, password, device)).toRequestBody(JSON)
        return call(request("auth", "login", auth = false).deviceHeader().post(body), LoginResponse.serializer())
    }

    /** §3.1 `POST /auth/logout` → 204. */
    suspend fun logout() {
        call<Unit>(request("auth", "logout").post(EMPTY), null)
    }

    /** §3.6 `GET /server` (auth). */
    suspend fun server(): ServerInfo = call(request("server"), ServerInfo.serializer())

    /** §3.6 `GET /health` (no auth). */
    suspend fun health(): Health = call(request("health", auth = false), Health.serializer())

    /**
     * §9.2 `POST /plays` `{clientNow, plays}` → the `200` answer. Timestamps are RFC 3339 UTC with ms (§2.10); a
     * null `queueId` is left out and the account key never goes out. A `413` is `SegnoError.Problem(413, …)`.
     */
    suspend fun plays(clientNowMs: Long, plays: List<io.github.segno_app.core.plays.PendingPlay>): io.github.segno_app.core.plays.PlaysAnswer {
        val body = buildJsonObject {
            put("clientNow", rfc3339(clientNowMs))
            put("plays", JsonArray(plays.map { play ->
                buildJsonObject {
                    put("playId", play.playId)
                    put("songId", play.songId)
                    put("clientPlayedAt", rfc3339(play.clientPlayedAt))
                    put("playedMs", play.playedMs)
                    play.queueId?.let { put("queueId", it) }
                    play.startedAt?.let { put("startedAt", rfc3339(it)) }
                }
            }))
        }
        return call(request("plays").post(body.toBody()), io.github.segno_app.core.plays.PlaysAnswer.serializer())
    }

    /** §3.2 `GET /me` (auth). */
    suspend fun me(): Me = call(request("me"), Me.serializer())

    /** §5.1 `GET /library` (auth). */
    suspend fun library(): LibraryInfo = call(request("library"), LibraryInfo.serializer())

    /**
     * §5.1 `GET /library/changes?cursor=&limit=` (auth; no `cursor` parameter when [cursor] is null). [ifNoneMatch]
     * goes out as `If-None-Match`; a `304` is [FeedAnswer.NotModified]. `410 cursor_expired` throws [SegnoError.Problem].
     */
    suspend fun changes(cursor: String?, limit: Int, ifNoneMatch: String? = null): FeedAnswer {
        val builder = request("library", "changes", query = mapOf("cursor" to cursor, "limit" to limit.toString()))
            .apply { if (ifNoneMatch != null) header("If-None-Match", ifNoneMatch) }
        val answer = send(builder)
        if (answer.status == 304) return FeedAnswer.NotModified
        return FeedAnswer.Page(decode(answer, FeedPage.serializer()), answer.etag)
    }

    /**
     * §5.6 `GET /search?q=&types=album,artist,song` with the per-type limits (`limits=`), mapped into today's
     * [io.github.segno_app.core.model.SearchResults] (playlists are not asked for). Matching and ranking are the server's.
     */
    suspend fun search(query: String, artistLimit: Int, albumLimit: Int, songLimit: Int): io.github.segno_app.core.model.SearchResults {
        val answer = call(request("search", query = mapOf("q" to query, "types" to "album,artist,song",
            "limits" to "album:$albumLimit,artist:$artistLimit,song:$songLimit")), SearchAnswer.serializer())
        return io.github.segno_app.core.model.SearchResults(
            artists = answer.artists?.items.orEmpty().map(SegnoMapping::artist),
            albums = answer.albums?.items.orEmpty().map { SegnoMapping.album(it) },
            songs = answer.songs?.items.orEmpty().map { SegnoMapping.song(it) },
        )
    }

    /** §5.2 `GET /artists/{id}?include=albums`: the artist and its albums in the server's order, with `appearsOn`. */
    suspend fun artist(id: String): ArtistAlbums {
        val answer = call(request("artists", id, query = mapOf("include" to "albums")), ArtistAnswer.serializer())
        return ArtistAlbums(SegnoMapping.artist(answer.artist), answer.albums.map { ArtistAlbum(SegnoMapping.album(it), it.appearsOn) })
    }

    /**
     * §6.5 `<serverUrl>/api/v1/covers/{coverId}?size=`. (ADR-015 §6): the size [CoverRendition] picks for
     * [size] from the server's [offered] sizes (`GET /server` `covers.sizes`; empty: `original`). Credential-free: the
     * token only ever goes in the `Authorization` header.
     */
    fun coverUrl(coverId: String, size: Int, offered: List<Int>, version: String? = null): String =
        url("covers", coverId, query = coverQuery(size, offered, version)).toString()

    private fun coverQuery(size: Int, offered: List<Int>, version: String?): Map<String, String?> {
        val rendition = CoverRendition.size(size, offered)
        // §6.5: a rendition URL with the renderer version is immutable; `original` is content-addressed (no `v`).
        return mapOf("size" to rendition, "v" to version?.takeIf { rendition != "original" })
    }

    /**
     * The cover's bytes at [coverUrl] for the server's [offered] sizes (authenticated). WebP
     * only, the same files the Mac asks for; the decoder takes whatever comes.
     */
    suspend fun cover(coverId: String, size: Int, offered: List<Int>, version: String? = null): ByteArray {
        val request = request("covers", coverId, query = coverQuery(size, offered, version)).header("Accept", "image/webp").build()
        val (status, bytes) = http.newCall(request).awaitResponse { it.code to (it.body?.limitedBytes(MAX_COVER_BYTES) ?: ByteArray(0)) }
        if (status !in 200..299) throw problem(status, "")
        return bytes
    }

    /**
     * §6.6 `POST /batch/waveforms` `{songIds}` (at most `limits.waveformBatch`): `items` decoded from base64, each
     * passing [io.github.segno_app.core.cache.WaveformStore.decode] (a bad blob counts as missing), `pending`, `missing`.
     */
    suspend fun waveforms(songIds: List<String>): WaveformBatch {
        val answer = call(request("batch", "waveforms").post(buildJsonObject { put("songIds", jsonIds(songIds)) }.toBody()), WaveformsAnswer.serializer())
        val items = answer.items.mapNotNull { (id, item) ->
            val blob = try { java.util.Base64.getDecoder().decode(item.data) } catch (_: IllegalArgumentException) { null }
            blob?.takeIf { io.github.segno_app.core.cache.WaveformStore.decode(it) != null }?.let { id to it }
        }.toMap()
        return WaveformBatch(items, answer.pending, (answer.missing + (answer.items.keys - items.keys)).distinct())
    }

    @Serializable private class WaveformsAnswer(
        val items: Map<String, Item> = emptyMap(), val pending: List<String> = emptyList(), val missing: List<String> = emptyList(),
    ) { @Serializable class Item(val data: String) }

    // ---- media (§6.1, §6.4; ADR-015 §1) ----

    /**
     * §6.1 `/songs/{id}/stream?format=original`, or `?format=opus&maxBitrate=128000` with `&offsetMs=` when [offsetMs] > 0
     * (Opus only). Credential-free; the song id is an encoded path segment.
     */
    fun streamUrl(songId: String, format: io.github.segno_app.core.playback.StreamFormat, offsetMs: Long = 0): String =
        mediaUrl(songId, "stream", format, offsetMs)

    /** §6.4 `/songs/{id}/download?format=…` (same formats as [streamUrl], never an offset). */
    fun downloadUrl(songId: String, format: io.github.segno_app.core.playback.StreamFormat): String = mediaUrl(songId, "download", format, 0)

    private fun mediaUrl(songId: String, kind: String, format: io.github.segno_app.core.playback.StreamFormat, offsetMs: Long): String =
        url("songs", songId, kind, query = if (format == io.github.segno_app.core.playback.StreamFormat.OPUS_128) {
            mapOf("format" to "opus", "maxBitrate" to "128000", "offsetMs" to offsetMs.takeIf { it > 0 }?.toString())
        } else {
            mapOf("format" to "original")
        }).toString()

    /** The headers of every media request: `Authorization: Bearer <token>` and `Segno-Device` (§2.1, §7.9.17). */
    fun mediaHeaders(): Map<String, String> = buildMap {
        token?.let { put("Authorization", "Bearer $it") }
        DeviceHeader.header?.let { put(DeviceHeader.HEADER, it) }
    }

    /**
     * §3.6 the probes' rule (ADR-015 §9): `GET /health` (no auth) answered with the decoded health object. Any other
     * answer, also a `200` that is not the health JSON (a captive portal), or no answer, is false.
     */
    suspend fun reachable(): Boolean = try {
        health()
        true
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: SegnoError) {
        false
    }

    // ---- writes (§5.3, §5.5). A `409`/`412` throws [SegnoError.Problem] with its `current`. ----

    /** §5.5 `PUT /albums/{id}/rating` `{"rating": 0..5}` → the server's `rating`. */
    suspend fun rateAlbum(id: String, rating: Int): Int {
        require(rating in 0..5)
        val body = buildJsonObject { put("rating", rating) }
        return call(request("albums", id, "rating").put(body.toBody()), RatingAnswer.serializer()).rating
    }

    /** §5.3 `POST /playlists` `{name, songIds}` with `Idempotency-Key` (§2.8) → `201` Playlist (the object, undecoded). */
    suspend fun createPlaylist(name: String, songIds: List<String>, idempotencyKey: String): JsonObject {
        val body = buildJsonObject { put("name", name); put("songIds", jsonIds(songIds)) }
        return call(request("playlists").post(body.toBody()).header("Idempotency-Key", idempotencyKey), JsonObject.serializer())
    }

    /**
     * §5.3 `POST /playlists/{id}/songs` `{songIds}` with `Idempotency-Key` (§2.8), no `If-Match` (append commutes) → `200`
     * Playlist. Sent once: a Segno without the key on this call would add the songs again.
     */
    suspend fun appendToPlaylist(id: String, songIds: List<String>, idempotencyKey: String): JsonObject {
        val body = buildJsonObject { put("songIds", jsonIds(songIds)) }
        return call(request("playlists", id, "songs").post(body.toBody().sentOnce()).header("Idempotency-Key", idempotencyKey), JsonObject.serializer())
    }

    /** §5.3 `PATCH /playlists/{id}` `{name}` with `If-Match: "<version>"` → `200` Playlist. */
    suspend fun renamePlaylist(id: String, name: String, version: Long): JsonObject {
        val body = buildJsonObject { put("name", name) }
        return call(request("playlists", id).patch(body.toBody()).ifMatch(version), JsonObject.serializer())
    }

    /** §5.3 `PUT /playlists/{id}` `{name, comment, public, songIds}` with `If-Match: "<version>"` → `200` Playlist. */
    suspend fun replacePlaylist(id: String, body: PlaylistBody, version: Long): JsonObject {
        // Every member goes out, a null `comment` too: a `PUT` is a whole replacement.
        val text = writeJson.encodeToString(PlaylistBody.serializer(), body)
        return call(request("playlists", id).put(text.toRequestBody(JSON)).ifMatch(version), JsonObject.serializer())
    }

    /** §5.3 `DELETE /playlists/{id}` with `If-Match: "<version>"` → `204`. */
    suspend fun deletePlaylist(id: String, version: Long) {
        call<Unit>(request("playlists", id).delete().ifMatch(version), null)
    }

    // ---- Auto-DJ (§10.1) ----

    /**
     * §10.1 `GET /autodj/stations` → the stations in the server's order; a missing or unknown `icon` is
     * [io.github.segno_app.core.model.Station.RADIO]. The row's `summary` is read, as the Mac shows it (BP-DJ-02); the longer
     * `description` (the Mac's row tooltip) has no touch equivalent here yet, so it is not read.
     * Without `autodj`, `404 not_found` throws [SegnoError.Problem].
     */
    suspend fun autodjStations(): List<io.github.segno_app.core.model.Station> =
        call(request("autodj", "stations").get(), StationsAnswer.serializer()).stations.map { s ->
            io.github.segno_app.core.model.Station(s.id, s.name, s.summary,
                s.icon?.takeIf { it in io.github.segno_app.core.model.Station.ICONS } ?: io.github.segno_app.core.model.Station.RADIO, s.albumCount)
        }

    /** §10.1 `DELETE /autodj/{station}/dislikes/{album}` → `204` (Undo; also for a removed album). */
    suspend fun autodjUndoDislike(station: String, album: String): Unit =
        call<Unit>(request("autodj", station, "dislikes", album).delete(), null)

    // ---- queue reads (§7.2, §10.1); Connect writes through [connectPlayback] ----

    /** §7.2 `GET /queues?fields=runs` (summaries, last played first). */
    suspend fun queues(): Dated<List<SegnoQueue>> = queueCall(request("queues", query = mapOf("fields" to "runs"))) {
        json.decodeFromString(Items.serializer(SegnoQueue.serializer()), it).items
    }

    /** §7.2 `GET /queues/{id}?include=songs`: the queue and its present songs as [io.github.segno_app.core.model.Song]s. */
    suspend fun queue(id: String): QueueWithSongs = queueCall(request("queues", id, query = mapOf("include" to "songs"))) {
        // The body is parsed once for both views.
        val tree = json.parseToJsonElement(it)
        val read = json.decodeFromJsonElement(QueueSongs.serializer(), tree)
        QueueWithSongs(json.decodeFromJsonElement(SegnoQueue.serializer(), tree), read.songs.mapValues { (_, s) -> SegnoMapping.song(s) })
    }.value

    // ==== Segno Connect (API §7.9) ====

    /** One Connect answer, mapped by the caller (every status; the body as text). An IOException means no answer. */
    class ConnectAnswer(val status: Int, val body: String, val serverTimeMs: Long?)

    /** `GET /api/v1/<segments>` as a [ConnectAnswer] (`live`). */
    suspend fun connectGet(vararg segments: String): ConnectAnswer = connect(request(*segments).get())

    /** `POST /api/v1/<segments>` with [body] (`live/command`, `live/edit`, `live/transfer`, `live/save-as-playlist`); [once]: see [sentOnce]. */
    suspend fun connectPost(body: JsonObject, vararg segments: String, once: Boolean = false): ConnectAnswer =
        connect(request(*segments).post(body.toBody().let { if (once) it.sentOnce() else it }))

    /**
     * §2.4 the holder's one write: `PATCH /queues/{id}/playback` with `Segno-Lease` and `If-Match`, and §2.9's
     * `Segno-Command` (plus `Segno-Command-Error`) when it carries out a routed command.
     */
    suspend fun connectPlayback(queueId: String, body: JsonObject, leaseId: String, version: Long?, commandId: String?,
        commandError: String?): ConnectAnswer = connect(request("queues", queueId, "playback").patch(body.toBody())
            .header("Segno-Lease", leaseId)
            .apply { version?.let { ifMatch(it) }; commandId?.let { header("Segno-Command", it) }; commandError?.let { header("Segno-Command-Error", it) } })

    private suspend fun connect(builder: Request.Builder): ConnectAnswer {
        val request = builder.build()
        val answer = http.newCall(request).awaitResponse { it.raw() }
        noteUpgrade(request.url, answer.finalUrl)
        return ConnectAnswer(answer.status, answer.body, answer.serverTimeMs)
    }

    /**
     * §2.3 `GET /events?since=` as a WebSocket. [pingMs]: OkHttp pings at this interval and fails the socket when no
     * pong comes (the lost-contact signal; Segno's own pings are answered by OkHttp unseen).
     */
    fun events(since: Long?, pingMs: Long, listener: okhttp3.WebSocketListener): okhttp3.WebSocket {
        val client = http.newBuilder().pingInterval(pingMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        return client.newWebSocket(request("events", query = mapOf("since" to since?.toString())).build(), listener)
    }

    /** One queue read: `2xx` → the value with `Segno-Server-Time`; anything else throws [SegnoError]. */
    private suspend fun <T> queueCall(builder: Request.Builder, decodeOk: (String) -> T): Dated<T> {
        val request = builder.build()
        // A `2xx` body is decoded where it is read (OkHttp's thread), not on the playback owner's.
        val (answer, decoded) = http.newCall(request).awaitResponse { response ->
            val raw = response.raw()
            raw to if (raw.status in 200..299) runCatching { decodeOk(raw.body) } else null
        }
        noteUpgrade(request.url, answer.finalUrl)
        if (decoded != null) {
            val value = decoded.getOrElse { e ->
                if (e is SerializationException || e is IllegalArgumentException) throw SegnoError.Decoding() else throw e
            }
            return Dated(value, answer.serverTimeMs)
        }
        throw problem(answer.status, answer.body)
    }

    private fun Request.Builder.ifMatch(version: Long): Request.Builder = header("If-Match", "\"$version\"")
    private fun JsonObject.toBody(): RequestBody = toString().toRequestBody(JSON)

    /**
     * For a `POST` that does its work again when it arrives twice (an append, a `next`): OkHttp repeats a request
     * whose connection broke before the answer, but never a one-shot body it began to send. The call then fails with an
     * IOException (no answer) instead. A connection that could not be opened is still retried; a redirect is not followed.
     */
    private fun RequestBody.sentOnce(): RequestBody = object : RequestBody() {
        override fun contentType() = this@sentOnce.contentType()
        override fun contentLength() = this@sentOnce.contentLength()
        override fun writeTo(sink: okio.BufferedSink) = this@sentOnce.writeTo(sink)
        override fun isOneShot() = true
    }

    /** `<base>/<segments>` (each one encoded: ids are opaque) with [query] in order; a null value is left out. */
    private fun url(vararg segments: String, query: Map<String, String?> = emptyMap()): HttpUrl = base.toHttpUrl().newBuilder()
        .apply { segments.forEach { addPathSegment(it) }; query.forEach { (k, v) -> if (v != null) addQueryParameter(k, v) } }.build()

    /**
     * A request at [url]`(segments, query)`; [auth]: with `Authorization` (when there is a token) and `Segno-Device`.
     * Without it the request says nothing about this phone: the health probe also goes out on unknown networks.
     */
    private fun request(vararg segments: String, query: Map<String, String?> = emptyMap(), auth: Boolean = true): Request.Builder =
        Request.Builder().url(url(*segments, query = query))
        .header("Accept", "application/json")
        .apply { if (auth) { token?.let { header("Authorization", "Bearer $it") }; deviceHeader() } }

    /** `Segno-Device` (§7.9.17: every authenticated request and the sign-in, §3.1). */
    private fun Request.Builder.deviceHeader(): Request.Builder = apply { DeviceHeader.header?.let { header(DeviceHeader.HEADER, it) } }

    private suspend fun <T> call(builder: Request.Builder, strategy: DeserializationStrategy<T>?): T {
        val answer = send(builder)
        if (answer.status == 304) throw problem(answer.status, answer.body)
        @Suppress("UNCHECKED_CAST")
        if (strategy == null) return Unit as T
        return decode(answer, strategy)
    }

    /** Sends the request; a `304` is returned (only a conditional request gets one), any other non-2xx throws. */
    private suspend fun send(builder: Request.Builder): RawAnswer {
        val request = builder.build()
        val answer = http.newCall(request).awaitResponse { it.raw() }
        noteUpgrade(request.url, answer.finalUrl)
        if (answer.status != 304 && answer.status !in 200..299) throw problem(answer.status, answer.body, answer.retryAfterSeconds)
        return answer
    }

    private fun <T> decode(answer: RawAnswer, strategy: DeserializationStrategy<T>): T {
        val body = answer.body
        return try {
            json.decodeFromString(strategy, body)
        } catch (_: SerializationException) {
            throw SegnoError.Decoding()
        } catch (_: IllegalArgumentException) {
            throw SegnoError.Decoding()
        }
    }

    private fun noteUpgrade(requested: HttpUrl, final: HttpUrl) {
        if (requested.isHttps || !final.isHttps || !final.host.equals(requested.host, ignoreCase = true)) return
        val suffix = requested.encodedPath.removePrefix(requested.encodedPath.substringBefore("/api/v1/"))
        if (!final.encodedPath.endsWith(suffix)) return
        val prefix = final.encodedPath.removeSuffix(suffix)
        upgradedServerUrl = final.newBuilder().username("").password("").encodedPath(prefix.ifEmpty { "/" }).query(null).fragment(null)
            .build().toString().let { if (prefix.isEmpty()) it.removeSuffix("/") else it }
    }

    private fun problem(status: Int, body: String, retryAfterSeconds: Long? = null): SegnoError.Problem {
        if (status == 401) return SegnoError.Problem(status, SegnoError.UNAUTHORIZED)
        // §2.3 problem+json; read from any JSON body (as the Mac app does), else no code (a proxy's error page).
        val parsed = try {
            json.parseToJsonElement(body) as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        // §2.3/§2.8: a `409 version_conflict` or a `412` carries the resource as the server has it now.
        val current = if (status == 409 || status == 412) parsed?.get("current") as? JsonObject else null
        val fields = (parsed?.get("errors") as? kotlinx.serialization.json.JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.str("field") }
        return SegnoError.Problem(status, parsed?.str("code")?.takeIf { it.isNotEmpty() }, current,
            retryAfterSeconds.takeIf { status == 429 }, fields)
    }

    @Serializable private class Items<T>(val items: List<T> = emptyList())
    @Serializable private class SearchAnswer(
        val albums: Items<SegnoAlbum>? = null, val artists: Items<SegnoArtist>? = null, val songs: Items<SegnoSong>? = null,
    )
    @Serializable private class RatingAnswer(val rating: Int)
    @Serializable private class QueueSongs(val songs: Map<String, SegnoSong> = emptyMap())
    @Serializable private class StationsAnswer(val stations: List<StationItem> = emptyList())
    @Serializable private class StationItem(val id: String, val name: String = "", val summary: String = "",
        val icon: String? = null, val albumCount: Int = 0)
    @Serializable private class ArtistAnswer(val artist: SegnoArtist, val albums: List<SegnoAlbum> = emptyList())

    private companion object {
        // coerceInputValues: an enum value Segno adds later (an Album `progress`) reads as its default (§2.6).
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false; coerceInputValues = true }
        /** Write bodies: every member goes out, nulls included (a `PUT` is a whole replacement). */
        val writeJson = Json { encodeDefaults = true; explicitNulls = true }
        val JSON = "application/json".toMediaType()
        /** §2.10: RFC 3339 UTC, always with milliseconds. */
        val TIMESTAMP: java.time.format.DateTimeFormatter =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC)
        fun rfc3339(ms: Long): String = TIMESTAMP.format(java.time.Instant.ofEpochMilli(ms))
        val EMPTY: RequestBody = ByteArray(0).toRequestBody(null)
    }
}

private data class RawAnswer(val status: Int, val body: String, val finalUrl: HttpUrl, val etag: String?,
    /** §2.2 `Segno-Server-Time` (ms since the epoch), null when absent. */
    val serverTimeMs: Long?,
    /** `Retry-After` in whole seconds (§3.1 `429`), null when absent or an HTTP date. */
    val retryAfterSeconds: Long? = null)

/** Segno's answers are far smaller; a larger body would only fill the memory. */
private const val MAX_BODY_BYTES = 64L * 1024 * 1024
/** A cover is a WebP of at most 1440 px, and a page asks for many at once. */
private const val MAX_COVER_BYTES = 16L * 1024 * 1024

private fun okhttp3.ResponseBody.limitedBytes(limit: Long = MAX_BODY_BYTES): ByteArray {
    if (contentLength() > limit) throw IOException("The answer is too large")
    val source = source()
    if (source.request(limit + 1)) throw IOException("The answer is too large")
    return source.readByteArray()
}

/** The answer with the body read as text (reads the body: call inside [awaitResponse]). */
private fun Response.raw() = RawAnswer(code, body?.limitedBytes()?.decodeToString().orEmpty(), request.url, header("ETag"), header("Segno-Server-Time")?.toLongOrNull(),
    header("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0 })

/**
 * Sends the call and runs [read] on OkHttp's thread with the response, closed afterwards (queue answers
 * decode off the caller's thread). No answer, or an [IOException] while reading, is [SegnoError.Network]; cancelling the
 * coroutine cancels the call.
 */
private suspend fun <T> Call.awaitResponse(read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWithException(SegnoError.Network(e))
        }
        override fun onResponse(call: Call, response: Response) {
            val answer = try {
                response.use(read)
            } catch (e: IOException) {
                continuation.resumeWithException(SegnoError.Network(e))
                return
            }
            continuation.resume(answer)
        }
    })
}

/**
 * The account key `(server.id, user.id)` (§3.6): one-way, so LAN and VPN addresses are the same account. 16 lower
 * hex digits, the form the account folders, queue files and the plays outbox use.
 */
object SegnoAccount {
    fun key(serverId: String, userId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        // Length-prefixed so ("ab", "c") and ("a", "bc") differ.
        val input = "segno:${serverId.length}:$serverId:${userId.length}:$userId"
        return digest.digest(input.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
    }
}
