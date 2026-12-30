package io.github.segno_app.core.testing

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest

/**
 * The Segno half of [FakeSegnoServer] (`/api/v1/…` except `/health`): sign-in and identity (§3.1, §3.2,
 * §3.6) and the library (§5.1 `GET /library` and the change feed, §5.2 `sort=name&fields=id`, §5.4 letters) over the
 * synthetic library. Device tokens are random per login. Synthetic values only.
 *
 * The writes (§5.5 album rating, §5.3 playlist create, append, rename, replace, delete) change the fake's own
 * state, are checked like Segno checks them (`If-Match` → `409 version_conflict` with `current`, none → `428`;
 * `Idempotency-Key` replayed, the same key with another body `400`), go into the change feed after the head cursor and
 * are reported to [hooks] (the records the device tests check).
 */
internal class FakeSegnoApi(
    private val username: String,
    private val password: () -> String,
    private val playlistName: () -> String,
    private val playlistSongIds: () -> List<String>,
    /** [FakeSegnoServer.albumList] (large-library tests): these albums (no songs) replace the synthetic ones. */
    private val generatedAlbums: () -> List<io.github.segno_app.core.model.Album>? = { null },
    /** [FakeSegnoServer.artistList]: these artists own the generated albums in turn. */
    private val generatedArtists: () -> List<io.github.segno_app.core.model.Artist>? = { null },
    /** [FakeSegnoServer.playlistList]. */
    private val generatedPlaylists: () -> List<io.github.segno_app.core.model.Playlist>? = { null },
    private val hooks: WriteHooks = WriteHooks(),
    /** Streams, downloads and the media features ([FakeSegnoServer.segnoMedia]). */
    private val media: FakeSegnoMedia = FakeSegnoMedia(),
    /** ADR-015 §10: this fake's `server.id` and `user.id` (one account per fake). */
    private val serverId: String = SERVER_ID,
    private val userId: String = USER_ID,
    /** §7 queues and leases ([FakeSegnoServer.segnoQueues]); not listed until its `level` is set. */
    private val queues: FakeSegnoQueues = FakeSegnoQueues().apply { level = null },
) {
    /** What the writes report; false from [rated] or [created] answers `503 unavailable`. */
    open class WriteHooks {
        open fun rated(albumId: String, rating: Int): Boolean = true
        open fun created(name: String, songIds: List<String>): Boolean = true
        open fun appended(playlistId: String, songIds: List<String>) {}
        /** A replace that dropped one entry: its position in the list before. */
        open fun removed(playlistId: String, index: Int) {}
        open fun renamed(playlistId: String, name: String) {}
        open fun deleted(playlistId: String) {}
        /** True: someone else changed the playlist just before this conditional write (a foreign `409`). */
        open fun foreignChange(): Boolean = false
    }

    init {
        // Hide/show, replaced files and removed albums go into the change feed after the head (§4.4).
        media.onChange = { type, id -> synchronized(lock) { log += if (type == "song") songChange(id) else albumChange(id) } }
        // §7.9: what Segno Connect reads from the library, and where its events go.
        queues.songJson = ::songRow
        queues.albumSongs = { id -> visibleAlbums.firstOrNull { it.id == id }?.let { album ->
            visibleSongs(album).map { it.first.id } + media.generatedSongs.filter { it.albumId == id }.sortedBy { it.track }.map { it.id } } }
        queues.playlistSongs = { id -> synchronized(lock) { playlist(id)?.songIds } }
        queues.stationPick = { station, exclude, skipped ->
            val body = """{"exclude":[${exclude.joinToString(",") { kotlinx.serialization.json.JsonPrimitive(it).toString() }}]""" +
                (skipped?.let { ""","skipped":"$it"""" } ?: "") + "}"
            val (album, code) = pick(station, exclude, skipped, body)
            FakeSegnoQueues.Pick(album?.id, album?.let { a -> visibleSongs(a).map { it.first.id } }.orEmpty(), code,
                media.stations.firstOrNull { it.id == station }?.name)
        }
        queues.disliked = { station, album -> media.dislikes.getOrPut(station) { ConcurrentHashMap.newKeySet() } += album }
        // Called under the queues' lock (FakeSegnoQueues.flush); `send` only enqueues.
        queues.push = { device, type, data -> sockets.forEach { (socket, owner) -> if (device == null || owner == device) socket.send(frame(type, data)) } }
    }

    // ---- the events socket (§7.9.3, §7.9.8) ----

    /** The open events sockets and their device. */
    private val sockets = ConcurrentHashMap<okhttp3.WebSocket, String>()
    private val frames = java.util.concurrent.atomic.AtomicLong()

    /** `{id, type, at, serverTime, data}` (Connect v2 string event IDs), on the queues' clock. */
    private fun frame(type: String, data: String): String {
        val at = FakeSegnoQueues.time(queues.nowMs())
        return """{"id":"${frames.incrementAndGet()}","type":"$type","at":"$at","serverTime":"$at","data":$data}"""
    }

    /**
     * `GET /events` as a WebSocket: `hello`, then the live view; afterwards every `live.updated` and the `queue.command`s
     * for this device. Simplified: no replay (`since` is ignored, the live view is sent anew), no `resync`, no other types.
     */
    private fun events(device: String): MockResponse = MockResponse().withWebSocketUpgrade(object : okhttp3.WebSocketListener() {
        override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
            // One step under the queues' lock (pushes take it too): registered, `hello`, then the live view.
            queues.opened(device, "Synthetic phone") { view ->
                sockets[webSocket] = device
                val revision = Regex(""""liveRevision":(\d+)""").find(view)?.groupValues?.get(1) ?: "1"
                // Connect v2 hello: {serverId, boot, serverTime, deviceId, heartbeatMs, liveRevision, resumed}.
                webSocket.send(frame("hello", """{"serverId":"$serverId","boot":1,"serverTime":"2026-11-08T10:15:30.123Z","deviceId":"$device",
                    "heartbeatMs":25000,"liveRevision":$revision,"resumed":false}"""))
                webSocket.send(frame("live.updated", view))
            }
        }
        override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) { webSocket.close(1000, null); gone(webSocket) }
        override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) = gone(webSocket)
        override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) = gone(webSocket)
    })

    private fun gone(socket: okhttp3.WebSocket) { sockets.remove(socket)?.let(queues::closed) }


    /** §4.5 the Song object of [id] as the index has it (synthetic, station-only, generated, override songs); null: unknown or hidden. */
    private fun songRow(id: String): String? {
        for (album in visibleAlbums + media.stationOnlyAlbums) {
            visibleSongs(album).firstOrNull { it.first.id == id }?.let { (track, number) -> return songJson(album, track, number) }
        }
        val names = (generatedAlbums()?.associate { it.id to it.name } ?: emptyMap()) + visibleAlbums.associate { it.id to it.name }
        return (generatedRows(names) + overrideRows()).asSequence().map { Json.parseToJsonElement(it).jsonObject }
            .firstOrNull { it["id"]?.jsonPrimitive?.content == id }?.get("data")?.toString()
    }

    /** The song's upsert (or its `delete` when it is not visible), then its album's upsert (counts changed). */
    private fun songChange(id: String): List<String> {
        val album = albums.first { album -> album.tracks.any { it.id == id } }
        val number = album.tracks.indexOfFirst { it.id == id } + 1
        val song = if (media.visible(id)) upsert("song", id, songJson(album, album.tracks[number - 1], number))
            else """{"op":"delete","type":"song","id":"$id"}"""
        return listOfNotNull(song, upsert("album", album.id, albumJson(album)).takeIf { album.id !in media.deletedAlbums })
    }

    /** A removed album: its songs' and its own `delete`s; back: its own upsert, then its visible songs'. */
    private fun albumChange(id: String): List<String> {
        val album = albums.first { it.id == id }
        return if (id in media.deletedAlbums) album.tracks.map { """{"op":"delete","type":"song","id":"${it.id}"}""" } +
            """{"op":"delete","type":"album","id":"$id"}"""
        else listOf(upsert("album", id, albumJson(album))) + visibleSongs(album).map { (track, number) -> upsert("song", track.id, songJson(album, track, number)) }
    }

    /** The album's songs clients see, with their track numbers. */
    private fun visibleSongs(album: SyntheticLibrary.Album) =
        album.tracks.mapIndexed { i, track -> track to i + 1 }.filter { (track, _) -> track.id !in media.hidden }
    private val visibleAlbums get() = albums.filter { it.id !in media.deletedAlbums }

    private val tokens = ConcurrentHashMap.newKeySet<String>()
    /** Every device token issued so far is revoked; the next authenticated request is `401`. */
    fun revokeTokens() = tokens.clear()
    /** The `device.id` each token was issued to (`updatedBy.deviceId`). */
    private val deviceOf = ConcurrentHashMap<String, String>()
    private val issued = AtomicInteger()

    fun answer(url: HttpUrl, request: RecordedRequest): MockResponse {
        val path = url.encodedPath.removePrefix("/api/v1/")
        if (path == "auth/login" && request.method == "POST") return login(request.body.readUtf8())
        val isMedia = path.startsWith("songs/") && (path.endsWith("/stream") || path.endsWith("/download"))
        if (isMedia) media.record(path, url, request)
        val token = request.getHeader("Authorization")?.removePrefix("Bearer ")
        if (token == null || token !in tokens) return problem(401, "unauthorized")
        media.apiRequests += "${request.method} $path"
        if (isMedia && request.method in setOf("GET", "HEAD")) return media.answer(path, url, request).apply {
            media.throttleBytes.takeIf { it > 0 }?.let { throttleBody(it, 100, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }
        if (path == "events" && request.method == "GET") return events(deviceOf[token] ?: "device")
        if (path == "queues" || path.startsWith("queues/") || path == "live" || path.startsWith("live/")) {
            val headers = request.headers.names().associateWith { request.getHeader(it)!! }
            val query = url.queryParameterNames.associateWith { url.queryParameter(it).orEmpty() }
            val answer = queues.handle(deviceOf[token] ?: "device", "Synthetic phone", request.method!!, path, query, headers, request.body.readUtf8())
            return MockResponse().setResponseCode(answer.status).setHeader("Segno-Server-Time", queues.nowMs().toString())
                .apply { answer.etag?.let { setHeader("ETag", it) } }
                .apply { if (answer.body.isNotEmpty()) setHeader("Content-Type", if (answer.status >= 400) "application/problem+json" else "application/json").setBody(answer.body) }
        }
        if (path == "plays" && request.method == "POST") return plays(request.body.readUtf8())
        if (path == "batch/waveforms" && request.method == "POST") return media.waveformBatch(request.body.readUtf8())
        if (path.startsWith("autodj/") && path.endsWith("/next") && request.method == "POST") return stationNext(path, request.body.readUtf8())
        if (path == "autodj/stations" && request.method == "GET") return stations()
        if (path.startsWith("autodj/") && path.contains("/dislikes/") && request.method in setOf("PUT", "DELETE")) return dislike(path, request.method!!)
        if (request.method != "GET") write(path, request, deviceOf[token] ?: "device")?.let { return it }
        return when (path) {
            "auth/logout" -> { tokens.remove(token); MockResponse().setResponseCode(204) }
            "server" -> json("""{"id":"$serverId","name":"Synthetic","software":{"name":"segno","version":"synthetic"},
                "apiVersions":[2],"features":{"changes":1,"letters":1,"playlists":1,"ratings":1,"playlistEdit":1${media.serverFeatures()}${queues.serverFeatures()}}${media.serverBlocks()}${queues.serverBlocks()},"connect":{"resultTimeoutMs":6000},"scanning":false,
                "limits":{"pageSize":500,"batchIds":500${media.playsPerUpload?.let { ""","playsPerUpload":$it""" } ?: ""}}}""")
            // §3.2: the calling device, the token's own (as Segno 5c24552 answers).
            "me" -> json("""{"id":"$userId","name":"$username","isAdmin":false,"libraries":[$LIBRARY],
                "device":{"id":"${deviceOf[token] ?: "device"}","name":"Synthetic phone"}}""")
            "library" -> json("""{"generation":"$GENERATION","counts":{"artists":1,"albums":${albums.size},
                "songs":${albums.sumOf { it.tracks.size }},"playlists":1},"lastScanAt":"2026-11-19T08:00:00.000Z",
                "scanning":false,"libraries":[$LIBRARY]}""")
            "library/changes" -> changes(url, request)
            "albums" -> ranked(url, albumsByName.map { it.id })
            "artists" -> ranked(url, listOf(ARTIST_ID))
            "letters" -> letters(url.queryParameter("type"))
            "search" -> search(url)
            else -> when {
                path.startsWith("artists/") -> artist(path.removePrefix("artists/"))
                path.startsWith("covers/") -> cover(path.removePrefix("covers/"), url.queryParameter("size"))
                else -> problem(404, "not_found")
            }
        }
    }

    /**
     * §10.1 `POST /autodj/{station}/next` `{exclude, skipped}`: the next album of the station's pool
     * ([FakeSegnoMedia.pool]) that station has not served yet, not excluded and not disliked there, as `{album, songs}`
     * (visible songs in track order); used up `404 nothing_to_play`; no `autodj` feature or an unknown station
     * `404 not_found`. Every request is recorded, with its `skipped`.
     */
    private fun stationNext(path: String, body: String): MockResponse {
        val station = path.removePrefix("autodj/").removeSuffix("/next")
        val fields = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
        val exclude = (fields?.get("exclude") as? kotlinx.serialization.json.JsonArray)?.map { it.jsonPrimitive.content }
        val skipped = (fields?.get("skipped") as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
        val (album, code) = pick(station, exclude, skipped, body)
        album ?: return problem(404, code!!)
        val songs = visibleSongs(album).joinToString(",") { (track, number) -> songJson(album, track, number) }
        return json("""{"album":${albumJson(album)},"songs":[$songs]}""").setHeader("Cache-Control", "no-store")
    }

    /**
     * The pick of [station] (the rules above); null and the problem code when there is none. Recorded in
     * [FakeSegnoMedia.stationRequests] with [body]: since Segno Connect also the picks Segno makes itself for
     * `live/command` (station start, refill, Skip album, Dislike), in the shape the removed `next` request had.
     */
    private fun pick(station: String, exclude: List<String>?, skipped: String?, body: String): Pair<SyntheticLibrary.Album?, String?> {
        media.stationRequests += FakeSegnoMedia.StationRequest(station, exclude, body, skipped)
        if (!knownStation(station)) return null to "not_found"
        val served = media.stationServed.getOrPut(station) { ConcurrentHashMap.newKeySet() }
        val disliked = media.dislikes[station].orEmpty()
        val album = synchronized(media.stationServed) {
            media.pool(station).firstOrNull { it !in served && it !in exclude.orEmpty() && it !in disliked }
                ?.let { id -> (visibleAlbums + media.stationOnlyAlbums).firstOrNull { it.id == id } }?.also { served += it.id }
        } ?: return null to "nothing_to_play"
        return album to null
    }

    private fun knownStation(station: String) = "autodj" in media.features && media.stations.any { it.id == station }

    /**
     * §10.1 `GET /autodj/stations`: [FakeSegnoMedia.stations] in order; `albumCount` = the pool without the
     * station's dislikes; `icon` left out when null. `404 not_found` without `autodj`.
     */
    private fun stations(): MockResponse {
        if ("autodj" !in media.features) return problem(404, "not_found")
        val rows = media.stations.joinToString(",") { station ->
            val count = media.pool(station.id).count { it !in media.dislikes[station.id].orEmpty() }
            """{"id":"${station.id}","name":"${station.name}","summary":"${station.summary}",""" +
                (station.icon?.let { """"icon":"$it",""" } ?: "") + """"albumCount":$count}"""
        }
        return json("""{"stations":[$rows]}""").setHeader("Cache-Control", "no-store")
    }

    /**
     * §10.1 `PUT`/`DELETE /autodj/{station}/dislikes/{album}` → `204`, idempotent. `404 not_found` without
     * `autodj` ≥ 3 or for an unknown station; a `PUT` of an unknown album `404 not_found` (a `DELETE` needs no album).
     * Every request is recorded.
     */
    private fun dislike(path: String, method: String): MockResponse {
        val station = path.removePrefix("autodj/").substringBefore("/dislikes/")
        val album = path.substringAfter("/dislikes/")
        media.dislikeRequests += FakeSegnoMedia.DislikeRequest(method, station, album)
        if (!knownStation(station) || media.autodjLevel < 3) return problem(404, "not_found")
        if (method == "PUT") {
            if (visibleAlbums.none { it.id == album }) return problem(404, "not_found")
            media.dislikes.getOrPut(station) { ConcurrentHashMap.newKeySet() } += album
        } else media.dislikes[station]?.remove(album)
        return MockResponse().setResponseCode(204)
    }

    private fun login(body: String): MockResponse {
        val fields = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return problem(400, "invalid_request")
        val user = fields["username"]?.jsonPrimitive?.content
        val secret = fields["password"]?.jsonPrimitive?.content
        if (user != username || secret != password()) return problem(401, "unauthorized")
        val device = fields["device"]?.jsonObject
        val token = "synthetic-device-token-${issued.incrementAndGet()}"
        tokens += token
        deviceOf[token] = device?.get("id")?.jsonPrimitive?.content ?: "device"
        return json("""{"token":"$token","user":{"id":"$userId","name":"$username","isAdmin":false},
            "device":{"id":"${device?.get("id")?.jsonPrimitive?.content ?: "device"}","name":"Synthetic phone"},
            "server":{"id":"$serverId","name":"Synthetic"}}""")
    }

    /** §9.2 `POST /plays`: per-play answers ([FakeSegnoMedia.recordPlays]), or the status the run set. */
    private fun plays(body: String): MockResponse {
        media.playsStatus?.let { return problem(it, if (it == 429) "rate_limited" else "unavailable") }
        val fields = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return problem(400, "invalid_request")
        val items = (fields["plays"] as? kotlinx.serialization.json.JsonArray)?.map { it.jsonObject }
            ?: return problem(400, "invalid_request")
        media.playsTooLargeAbove?.let { if (items.size > it) return problem(413, "payload_too_large") }
        fun text(o: kotlinx.serialization.json.JsonObject, key: String) = (o[key] as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeUnless { it is kotlinx.serialization.json.JsonNull }?.content
        return json(media.recordPlays(items.map { o ->
            FakeSegnoMedia.Play((text(o, "playInstanceId") ?: text(o, "playId")).orEmpty(), text(o, "songId").orEmpty(), (text(o, "playedAt") ?: text(o, "clientPlayedAt")).orEmpty(),
                text(o, "playedMs")?.toLongOrNull() ?: 0, text(o, "queueId"))
        }))
    }

    /** §5.1: a paged snapshot (`s<offset>` cursors), then the head cursor answering `changes` with nothing new. */
    private fun changes(url: HttpUrl, request: RecordedRequest): MockResponse {
        val limit = (url.queryParameter("limit")?.toIntOrNull() ?: 500).coerceIn(1, 500)
        val cursor = url.queryParameter("cursor")
        val (head, logged) = synchronized(lock) { "h${log.size + 1}" to log.toList() }
        // `h<n>` has seen the first n - 1 logged writes; the head has seen them all.
        val seen = cursor?.takeIf { it.startsWith("h") }?.drop(1)?.toIntOrNull()
        if (seen != null) {
            if (seen < 1 || seen > logged.size + 1) return problem(410, "cursor_expired")
            if (seen == logged.size + 1 && request.getHeader("If-None-Match") == "\"$head\"") {
                return MockResponse().setResponseCode(304).setHeader("ETag", "\"$head\"")
            }
            return page("changes", logged.drop(seen - 1), head, hasMore = false)
        }
        val offset = when {
            cursor == null -> 0
            cursor.startsWith("s") -> cursor.drop(1).toIntOrNull() ?: return problem(410, "cursor_expired")
            else -> return problem(410, "cursor_expired")
        }
        val all = snapshot()
        val next = offset + limit
        // The last snapshot page continues with the head cursor, whose first answer is phase `changes`.
        return page("snapshot", all.drop(offset).take(limit), if (next < all.size) "s$next" else head, hasMore = true)
    }

    private fun page(phase: String, changes: List<String>, cursor: String, hasMore: Boolean) =
        json("""{"phase":"$phase","changes":[${changes.joinToString(",")}],"cursor":"$cursor","hasMore":$hasMore}""")
            .setHeader("ETag", "\"$cursor\"")

    /** §5.1 order: artists, albums, songs, playlists, then the caller's resume points. */
    private fun snapshot(): List<String> = (generatedAlbums()?.let { generatedSnapshot(it, generatedArtists().orEmpty()) } ?:
        listOf(upsert("artist", ARTIST_ID, artistJson())) +
            visibleAlbums.map { upsert("album", it.id, albumJson(it)) } +
            visibleAlbums.flatMap { album -> visibleSongs(album).map { (track, number) -> upsert("song", track.id, songJson(album, track, number)) } } +
            overrideRows() + generatedRows(visibleAlbums.associate { it.id to it.name }) + playlistRows()) + media.resumeItems()

    /**
     * The fake server's overrides in Segno's shape (large-library and list tests): [albums] replace the synthetic
     * ones (a synthetic album id keeps its songs); their owner is [artists] in turn when given, else the album's own
     * `artistId` (or the synthetic artist); added dates fall with the list index, so `added` order is the list's order;
     * [FakeSegnoServer.playlistList] gives the playlists (only `playlist-1` has songs).
     */
    private fun generatedSnapshot(albums: List<io.github.segno_app.core.model.Album>, artists: List<io.github.segno_app.core.model.Artist>): List<String> {
        fun text(value: String) = kotlinx.serialization.json.JsonPrimitive(value).toString()
        val start = java.time.Instant.parse("2026-01-02T03:04:05Z")
        val owners = albums.mapIndexed { i, album ->
            if (artists.isNotEmpty()) artists[i % artists.size].let { it.id to it.name }
            else album.artistId?.let { it to (album.artist ?: it) } ?: (ARTIST_ID to ARTIST_NAME)
        }
        val artistRows = (artists.map { it.id to it.name } + owners).distinctBy { it.first }.map { (id, name) ->
            upsert("artist", id, """{"id":${text(id)},"name":${text(name)},"sortName":${text(name)},${order(name)},
                "genres":${artistGenres(id)},"albumCount":${owners.count { it.first == id }},"songCount":0,${artistLook(id)},"userRating":0,
                "starredAt":null,"playCount":0,"lastPlayedAt":null}""")
        }
        val synthetic = SyntheticLibrary.albums.associateBy { it.id }
        val albumRows = albums.mapIndexed { i, album ->
            val (ownerId, ownerName) = owners[i]
            val ref = """{"id":${text(ownerId)},"name":${text(ownerName)}}"""
            val songs = synthetic[album.id]?.tracks?.size ?: media.generatedSongs.count { it.albumId == album.id }
            upsert("album", album.id, """{"id":${text(album.id)},"name":${text(album.name)},"sortName":${text(album.name)},${order(album.name)},
                "artistName":${text(ownerName)},"artists":[$ref],"isCompilation":false,"year":2026,"releaseDate":{"year":2026,"month":1},
                "originalReleaseDate":null,"genres":[],"releaseTypes":["album"],"songCount":$songs,"durationMs":${(album.duration ?: 0) * 1000L},"discs":[],
                "cover":${cover(album.id)},"accent":${accent(album.id)},"createdAt":"${start.minusSeconds(i.toLong())}","userRating":0,"starredAt":null,
                "playCount":0,"lastPlayedAt":null,"credit":[{"text":${text(ownerName)},"artistId":${text(ownerId)}}]}""")
        }
        val songRows = albums.mapNotNull { synthetic[it.id] }.flatMap { album ->
            album.tracks.mapIndexed { i, track -> upsert("song", track.id, songJson(album, track, i + 1)) }
        }
        return artistRows + albumRows + songRows + generatedRows(albums.associate { it.id to it.name }) + playlistRows()
    }

    /** The [FakeSegnoMedia.generatedSongs] of the albums in [names] (id → name), streaming track-1's original. */
    private fun generatedRows(names: Map<String, String>): List<String> {
        fun text(value: String) = kotlinx.serialization.json.JsonPrimitive(value).toString()
        val template = SyntheticLibrary.albums[0].let { it to it.tracks[0] }
        return media.generatedSongs.filter { it.albumId in names }.map { g ->
            val json = songJson(template.first, template.second, g.track)
                .replace(""""id":"${template.second.id}"""", """"id":${text(g.id)}""")
                .replace(""""title":"${template.second.title}","sortTitle":"${template.second.title}"""",
                    """"title":${text("Track ${g.albumId}.${g.track}")},"sortTitle":${text("Track ${g.albumId}.${g.track}")}""")
                .replace(""""albumId":"${template.first.id}"""", """"albumId":${text(g.albumId)}""")
                .replace(""""albumName":"${template.first.name}"""", """"albumName":${text(names.getValue(g.albumId))}""")
                .replace(""""cover":${cover(template.first.id)}""", """"cover":${cover(g.albumId)}""")
            upsert("song", g.id, json)
        }
    }

    /**
     * An index row for each [FakeSegnoMedia.originalOverrides] song outside the synthetic
     * library (e.g. BAT-3's `bat3-opus-*`), in the first album after its own songs, with the `contentHash` of its bytes,
     * so a read-ahead or kept download of it is asked.
     */
    private fun overrideRows(): List<String> {
        val album = media.overrideAlbum?.let { id -> albums.firstOrNull { it.id == id } } ?: albums.firstOrNull() ?: return emptyList()
        val known = SyntheticLibrary.albums.flatMap { it.tracks }.map { it.id }.toSet()
        return media.originalOverrides.filterKeys { it !in known }.entries.sortedBy { it.key }.mapIndexed { i, (id, file) ->
            val (bytes, type) = file
            val opus = "ogg" in type || "opus" in type
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            upsert("song", id, """{"id":"$id","title":"$id","sortTitle":"$id","albumId":"${album.id}",
                "albumName":"${album.name}","artistName":"$ARTIST_NAME","artists":[$ARTIST_REF],"albumArtistName":"$ARTIST_NAME",
                "albumArtists":[$ARTIST_REF],"track":${album.tracks.size + i + 1},"disc":1,"discSubtitle":null,"durationMs":240000,
                "sampleCount":null,"year":2026,"genres":[],"tags":[],
                "file":{"suffix":"${if (opus) "opus" else "flac"}","contentType":"$type","codec":"${if (opus) "opus" else "flac"}",
                "bitRate":0,"bitDepth":null,"sampleRate":${if (opus) 48000 else 44100},"channels":2,"sizeBytes":${bytes.size},
                "contentHash":"$hash"},
                "replayGain":{"trackGainDb":null,"trackPeak":null,"albumGainDb":null,"albumPeak":null},"cover":${cover(album.id)},
                "waveform":null,"createdAt":"2026-01-02T03:04:05.000Z","updatedAt":"2026-01-02T03:04:05.000Z","userRating":0,
                "starredAt":null,"playCount":0,"lastPlayedAt":null,"credit":[{"text":"$ARTIST_NAME","artistId":"$ARTIST_ID"}]}""")
        }
    }

    /** The playlists: [FakeSegnoServer.playlistList] when set (only `playlist-1` has songs), else `playlist-1`; after a write, as written. */
    private fun playlistRows(): List<String> = synchronized(lock) {
        val ids = (generatedPlaylists()?.map { it.id } ?: listOf(PLAYLIST_ID)) + created
        ids.mapNotNull { id -> playlist(id)?.let { upsert("playlist", id, playlistJson(it, songs = true)) } }
    }

    // ---- writes ----

    private class FakePlaylist(val id: String, var name: String, var comment: String?, var public: Boolean, var version: Long,
        var songIds: List<String>, var updatedBy: String?)

    private val lock = Any()
    /** Feed changes after the snapshot's head, in order (`h<n>` has seen the first n - 1). */
    private val log = mutableListOf<String>()
    private val written = mutableMapOf<String, FakePlaylist>()
    private val deleted = mutableSetOf<String>()
    private val created = mutableListOf<String>()
    private val albumRatings = ConcurrentHashMap<String, Int>()
    /** Idempotency-Key → (path and body sent, answer body). */
    private val keys = mutableMapOf<String, Pair<String, String>>()

    /** The playlist as it is now (written, or the fake server's), null when unknown or deleted. Under [lock]. */
    private fun playlist(id: String): FakePlaylist? {
        if (id in deleted) return null
        written[id]?.let { return it }
        val base = generatedPlaylists()?.firstOrNull { it.id == id }?.let { p ->
            FakePlaylist(p.id, p.name, null, false, 1, if (p.id == PLAYLIST_ID) playlistSongIds() else emptyList(), null)
        } ?: if (id == PLAYLIST_ID && generatedPlaylists() == null) FakePlaylist(id, playlistName(), null, false, 1, playlistSongIds(), null) else null
        return base?.also { written[id] = it }
    }

    private fun write(path: String, request: RecordedRequest, device: String): MockResponse? {
        val parts = path.split('/')
        val body = request.body.readUtf8()
        val fields = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
        return synchronized(lock) {
            when {
                parts.size == 3 && parts[0] == "albums" && parts[2] == "rating" && request.method == "PUT" -> {
                    val rating = fields?.get("rating")?.jsonPrimitive?.content?.toIntOrNull()
                    if (rating == null || rating !in 0..5) return@synchronized problem(400, "invalid_request")
                    if (albums.none { it.id == parts[1] }) return@synchronized problem(404, "not_found")
                    if (!hooks.rated(parts[1], rating)) return@synchronized problem(503, "unavailable")
                    albumRatings[parts[1]] = rating
                    log += """{"op":"upsert","type":"userdata","id":"album:${parts[1]}","data":{"rating":$rating,"starredAt":null,"playCount":0,"lastPlayedAt":null}}"""
                    json("""{"rating":$rating}""")
                }
                path == "playlists" && request.method == "POST" -> create(request.getHeader("Idempotency-Key"), body, fields, device)
                parts.size == 3 && parts[0] == "playlists" && parts[2] == "songs" && request.method == "POST" -> {
                    val key = request.getHeader("Idempotency-Key")
                    replay(key, path, body, 200)?.let { return@synchronized it }
                    val p = playlist(parts[1]) ?: return@synchronized problem(404, "not_found")
                    val ids = fields?.ids() ?: return@synchronized problem(400, "invalid_request")
                    p.songIds = p.songIds + ids
                    changed(p, device)
                    hooks.appended(p.id, ids)
                    val answer = playlistJson(p, songs = false)
                    if (key != null) keys[key] = path + body to answer
                    json(answer)
                }
                parts.size == 2 && parts[0] == "playlists" && request.method in setOf("PATCH", "PUT", "DELETE") ->
                    conditional(parts[1], request, fields, device)
                else -> null
            }
        }
    }

    /** §2.8: the first answer again for a [key] seen before, `400` when it came with another path or body; null for a new one. */
    private fun replay(key: String?, path: String, body: String, status: Int): MockResponse? = key?.let(keys::get)?.let { (sent, answer) ->
        if (sent == path + body) json(answer).setResponseCode(status) else problem(400, "invalid_request")
    }

    private fun create(key: String?, body: String, fields: kotlinx.serialization.json.JsonObject?, device: String): MockResponse {
        replay(key, "playlists", body, 201)?.let { return it }
        val name = fields?.get("name")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return problem(400, "invalid_request")
        val ids = fields.ids() ?: return problem(400, "invalid_request")
        if (!hooks.created(name, ids)) return problem(503, "unavailable")
        val p = FakePlaylist("playlist-c${created.size + 1}", name, null, false, 1, ids, device)
        written[p.id] = p
        created += p.id
        log += upsert("playlist", p.id, playlistJson(p, songs = true))
        val answer = playlistJson(p, songs = false)
        if (key != null) keys[key] = "playlists$body" to answer
        return json(answer).setResponseCode(201)
    }

    /** `PATCH`/`PUT`/`DELETE` (Connect v2 last-write-wins; optional `If-Match` still honoured if sent). Under [lock]. */
    private fun conditional(id: String, request: RecordedRequest, fields: kotlinx.serialization.json.JsonObject?, device: String): MockResponse {
        val p = playlist(id) ?: return problem(404, "not_found")
        val match = request.getHeader("If-Match")
        if (hooks.foreignChange()) changed(p, OTHER_DEVICE)
        if (match != null && match != "\"${p.version}\"") return problem(409, "version_conflict", playlistJson(p, songs = true))
        when (request.method) {
            "PATCH" -> {
                fields?.get("name")?.jsonPrimitive?.content?.let { p.name = it; hooks.renamed(id, it) }
                changed(p, device)
            }
            "PUT" -> {
                val ids = fields?.ids() ?: return problem(400, "invalid_request")
                val before = p.songIds
                p.name = fields["name"]?.jsonPrimitive?.content ?: p.name
                p.comment = (fields["comment"] as? kotlinx.serialization.json.JsonPrimitive)?.takeUnless { it is kotlinx.serialization.json.JsonNull }?.content
                p.public = fields["public"]?.jsonPrimitive?.content == "true"
                p.songIds = ids
                changed(p, device)
                if (ids.size == before.size - 1) hooks.removed(id, before.indices.first { i -> before[i] != ids.getOrNull(i) })
            }
            else -> {
                deleted += id
                log += """{"op":"delete","type":"playlist","id":"$id"}"""
                hooks.deleted(id)
                return MockResponse().setResponseCode(204)
            }
        }
        return json(playlistJson(p, songs = false))
    }

    private fun changed(p: FakePlaylist, device: String) {
        p.version++
        p.updatedBy = device
        log += upsert("playlist", p.id, playlistJson(p, songs = true))
    }

    private fun kotlinx.serialization.json.JsonObject.ids(): List<String>? =
        (this["songIds"] as? kotlinx.serialization.json.JsonArray)?.map { it.jsonPrimitive.content }

    private fun upsert(type: String, id: String, data: String) = """{"op":"upsert","type":"$type","id":"$id","data":$data}"""

    private fun ranked(url: HttpUrl, ids: List<String>): MockResponse {
        val offset = url.queryParameter("offset")?.toIntOrNull() ?: 0
        val limit = (url.queryParameter("limit")?.toIntOrNull() ?: 100).coerceIn(1, 500)
        val items = ids.drop(offset).take(limit).joinToString(",") { """{"id":"$it"}""" }
        return json("""{"items":[$items],"offset":$offset,"limit":$limit,"total":${ids.size},"generation":"$GENERATION"}""")
    }

    /** The album's rating: written through §5.5, else [FakeSegnoMedia.albumRatings]. */
    private fun rating(albumId: String): Int = albumRatings[albumId] ?: media.albumRatings[albumId] ?: 0

    private fun letters(type: String?): MockResponse {
        val names = if (type == "artist") listOf(ARTIST_NAME) else albumsByName.map { it.name }
        var offset = 0
        val runs = names.groupBy { letterOf(it) }.entries.joinToString(",") { (letter, members) ->
            """{"letter":"$letter","count":${members.size},"offset":$offset}""".also { offset += members.size }
        }
        return json("""{"type":"$type","total":${names.size},"generation":"$GENERATION","letters":[$runs]}""")
    }

    /** §5.2 `GET /artists/{id}?include=albums`: own albums by release date, then sortName (none appear only on tracks). */
    private fun artist(id: String): MockResponse {
        if (id != ARTIST_ID) return problem(404, "not_found")
        // Every synthetic album is released 2026-01, so the order is the sortName's.
        val own = albums.sortedBy { it.name }
        return json("""{"artist":${artistJson()},"albums":[${own.joinToString(",") { albumJson(it).removeSuffix("}") + ""","appearsOn":false}""" }}]}""")
    }

    /**
     * §5.6 `GET /search`: every query word must prefix-match a word of the name or an artist name (songs also their
     * album name), case-insensitive; empty `q` is 400. Ranking is name order (the synthetic library is too small to tell).
     */
    private fun search(url: HttpUrl): MockResponse {
        val words = url.queryParameter("q").orEmpty().lowercase().split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return problem(400, "invalid_request")
        val types = url.queryParameter("types")?.split(',')?.toSet() ?: setOf("album", "artist", "song", "playlist")
        fun matches(vararg texts: String) = texts.joinToString(" ").lowercase().split(' ').let { have -> words.all { w -> have.any { it.startsWith(w) } } }
        // A generated list (large-library tests) is searched by album name too.
        val generated = generatedAlbums()?.filter { matches(it.name) }?.map { a ->
            val name = kotlinx.serialization.json.JsonPrimitive(a.name).toString()
            """{"id":${kotlinx.serialization.json.JsonPrimitive(a.id)},"name":$name,"artistName":"$ARTIST_NAME","artists":[$ARTIST_REF],
                "songCount":${media.generatedSongs.count { it.albumId == a.id }},"cover":${cover(a.id)}}"""
        }.orEmpty()
        val foundAlbums = if ("album" in types) albumsByName.filter { matches(it.name, ARTIST_NAME) }.map { albumJson(it) } + generated else emptyList()
        val foundSongs = if ("song" in types) albums.flatMap { album -> album.tracks.mapIndexedNotNull { i, track ->
            if (matches(track.title, ARTIST_NAME, album.name)) songJson(album, track, i + 1) else null } } else emptyList()
        val foundArtists = if ("artist" in types && matches(ARTIST_NAME)) listOf(artistJson()) else emptyList()
        fun section(items: List<String>) = """{"items":[${items.joinToString(",")}],"total":${items.size}}"""
        return json("""{"albums":${section(foundAlbums)},"artists":${section(foundArtists)},"songs":${section(foundSongs)}}""")
    }

    /**
     * §6.5 `GET /covers/{coverId}?size=`: the synthetic album cover; only the offered sizes
     * ([FakeSegnoMedia.coverSizes]) and `original`, others 400; unknown ids 404.
     */
    private fun cover(coverId: String, size: String?): MockResponse {
        media.coverRequests += "$coverId?size=$size"
        if (coverId in media.failingCovers) return problem(500, "internal")
        if (size != "original" && size !in media.coverSizes.map { it.toString() }) return problem(400, "invalid_request")
        media.coverOverrides[coverId]?.let { return MockResponse().setHeader("Content-Type", "image/jpeg").setBody(okio.Buffer().write(it)) }
        val album = albums.firstOrNull { "cv_${it.id}" == coverId } ?: return problem(404, "not_found")
        return MockResponse().setHeader("Content-Type", "image/jpeg").setBody(okio.Buffer().write(album.coverBytes()))
    }

    private fun artistJson() = """{"id":"$ARTIST_ID","name":"$ARTIST_NAME","sortName":"$ARTIST_NAME",${order(ARTIST_NAME)},
        "genres":${artistGenres(ARTIST_ID)},"albumCount":${albums.size},"songCount":${albums.sumOf { it.tracks.size }},${artistLook(ARTIST_ID)},
        "userRating":0,"starredAt":null,"playCount":0,"lastPlayedAt":null,"updatedAt":"2026-01-02T03:04:05.000Z"}"""

    private fun albumJson(album: SyntheticLibrary.Album): String {
        // §4.4: a hidden song is not counted.
        val shown = visibleSongs(album).map { it.first }
        val duration = shown.sumOf { durationMs(it) }
        // BP-LIST-02 §4.5: every synthetic album is released 2026-01 and added at the same moment, so its `releaseKey` is
        // its place in the ties' order (sortName, then id: name order).
        val releaseKey = "%04x".format(albumsByName.indexOfFirst { it.id == album.id })
        return """{"id":"${album.id}","name":"${album.name}","sortName":"${album.name}",${order(album.name)},"libraryId":"lib_1",
            "artistName":"$ARTIST_NAME","artists":[$ARTIST_REF],"isCompilation":false,"year":2026,
            "releaseDate":{"year":2026,"month":1},"originalReleaseDate":null,"genres":[],"releaseTypes":["album"],"tags":[],
            "recordLabel":null,"catalogNumber":null,"songCount":${shown.size},"durationMs":$duration,
            "discs":${discsJson(shown, duration)},"replayGain":null,
            "cover":${cover(album.id)},"accent":${accent(album.id)},"waveformsReady":0,"sizeBytes":0,"createdAt":"2026-01-02T03:04:05.000Z",
            "updatedAt":"2026-01-02T03:04:05.000Z","userRating":${rating(album.id)},"starredAt":null,
            "playCount":${if (album.id in media.albumsStartedAt) 1 else 0},"lastPlayedAt":${media.albumsStartedAt[album.id]?.let { "\"$it\"" } ?: "null"},
            "lastStartedAt":${media.albumsStartedAt[album.id]?.let { "\"$it\"" } ?: "null"},
            "credit":[{"text":"$ARTIST_NAME","artistId":"$ARTIST_ID"}],"releaseKey":"$releaseKey"}"""
    }

    /** §4.4 `discs`: one disc unless [FakeSegnoMedia.songDiscs] spreads the album's songs (Fx4's multi-disc album). */
    private fun discsJson(shown: List<SyntheticLibrary.Track>, duration: Long): String {
        if (shown.none { it.id in media.songDiscs }) return """[{"disc":1,"title":null,"songCount":${shown.size},"durationMs":$duration}]"""
        return shown.groupBy { media.songDiscs[it.id] ?: 1 }.toSortedMap().entries.joinToString(",", "[", "]") { (disc, songs) ->
            val title = media.discTitles[disc]?.let { kotlinx.serialization.json.JsonPrimitive(it).toString() } ?: "null"
            """{"disc":$disc,"title":$title,"songCount":${songs.size},"durationMs":${songs.sumOf { durationMs(it) }}}"""
        }
    }

    private fun songJson(album: SyntheticLibrary.Album, track: SyntheticLibrary.Track, number: Int) =
        """{"id":"${track.id}","title":"${track.title}","sortTitle":"${track.title}","albumId":"${album.id}",
            "albumName":"${album.name}","artistName":"$ARTIST_NAME","artists":[$ARTIST_REF],"albumArtistName":"$ARTIST_NAME",
            "albumArtists":[$ARTIST_REF],"track":$number,"disc":${media.songDiscs[track.id] ?: 1},"discSubtitle":${media.songDiscs[track.id]?.let { media.discTitles[it] }?.let { kotlinx.serialization.json.JsonPrimitive(it).toString() } ?: "null"},"durationMs":${durationMs(track)},
            "sampleCount":${track.sourceFrames},"year":2026,"genres":[],"tags":[],
            "file":${fileJson(track)},
            "replayGain":${media.replayGain[track.id] ?: NO_GAIN},"cover":${cover(album.id)},
            "waveform":null,"createdAt":"2026-01-02T03:04:05.000Z","updatedAt":"2026-01-02T03:04:05.000Z","userRating":0,
            "starredAt":null,"playCount":0,"lastPlayedAt":null,"credit":[{"text":"$ARTIST_NAME","artistId":"$ARTIST_ID"}]}"""

    private fun playlistJson(p: FakePlaylist, songs: Boolean): String {
        fun text(value: String?) = value?.let { kotlinx.serialization.json.JsonPrimitive(it).toString() } ?: "null"
        val by = p.updatedBy?.let { """{"deviceId":${text(it)},"deviceName":"Synthetic phone"}""" } ?: "null"
        return """{"id":${text(p.id)},"name":${text(p.name)},"comment":${text(p.comment)},"owner":{"id":"$USER_ID","name":"$username"},
            "public":${p.public},"readOnly":false,"songCount":${p.songIds.size},"durationMs":0,"cover":null,"accent":null,"version":${p.version},
            "createdAt":"2026-01-02T03:04:05.000Z","updatedAt":"2026-01-02T03:04:05.000Z","updatedBy":$by""" +
            (if (songs) ""","songIds":[${p.songIds.joinToString(",") { text(it) }}]}""" else "}")
    }

    /** §6.7 Accent for [albumId] from [FakeSegnoMedia.accents], else null. */
    private fun accent(albumId: String): String = accentJson(albumId, media.accents[albumId], media.accentKinds[albumId] ?: "chromatic")

    /**
     * §6.7 Accent (version 2, with the palette) `#RRGGBB` [hex] of [kind] of the cover `cv_<ownerId>`; "null" without one.
     * The synthetic palette (BP-ACC-03) is [hex] for `raw`, `text` and `backdrop.color` with a white `onAccent`; a grey kind
     * (`neutral`, `tintedNeutral`) gets Segno's near-white `raw` and dark `onAccent` of its #5D5D5D golden row. Wash .16, strength 1.
     */
    private fun accentJson(ownerId: String, hex: String?, kind: String = "chromatic"): String {
        hex ?: return "null"
        val rgb = (0 until 3).map { hex.substring(1 + 2 * it, 3 + 2 * it).toInt(16) / 255.0 }
        val grey = kind == "neutral" || kind == "tintedNeutral"
        val (raw, text, onAccent) = if (grey) Triple("#D7D7D7", "#B4B4B4", "#272727") else Triple(hex, hex, "#FFFFFF")
        return """{"algorithm":"segno-artwork-accent","version":2,"coverId":"cv_$ownerId","kind":"$kind","color":"$hex","rgb":[${rgb.joinToString(",")}],""" +
            """"raw":"$raw","text":"$text","onAccent":"$onAccent","washOpacity":0.16,"backdrop":{"color":"$hex","strength":1.0}}"""
    }

    /** [FakeSegnoMedia.artistGenres] of [artistId] as a JSON array. */
    private fun artistGenres(artistId: String) =
        media.artistGenres[artistId].orEmpty().joinToString(",", "[", "]") { kotlinx.serialization.json.JsonPrimitive(it).toString() }

    /** `"accent":…,"cover":…` of [artistId]: with an [FakeSegnoMedia.artistAccents] entry the cover `cv_<id>` and its accent. */
    private fun artistLook(artistId: String): String {
        val hex = media.artistAccents[artistId] ?: return """"accent":null,"cover":null"""
        return """"accent":${accentJson(artistId, hex)},"cover":${cover(artistId)}"""
    }

    private fun cover(albumId: String) =
        """{"id":"cv_$albumId","etag":"\"e-$albumId\"","sizes":[${media.coverSizes.joinToString(",")}],"original":{"width":600,"height":600}}"""

    /** §4.5 `file`. `contentHash` is the SHA-256 of what `format=original` serves ([FakeSegnoMedia.contentHash]). */
    private fun fileJson(track: SyntheticLibrary.Track): String {
        val opus = track.id in media.opusOriginals
        return """{"suffix":"${if (opus) "opus" else "flac"}","contentType":"${if (opus) "audio/ogg" else "audio/flac"}",
            "codec":"${if (opus) "opus" else "flac"}","bitRate":${if (opus) 96000 else 0},"bitDepth":${if (opus) "null" else "16"},
            "sampleRate":${if (opus) 48000 else 44100},"channels":2,"sizeBytes":${media.originalBytes(track).size},
            "contentHash":"${media.contentHash(track)}"}"""
    }

    private fun durationMs(track: SyntheticLibrary.Track) = track.sourceFrames * 1000L / 44_100

    companion object {
        const val SERVER_ID = "5e9c0a1b-2d3f-4e5a-8b6c-7d8e9f0a1b2c"
        const val USER_ID = "u_synthetic"
        const val ARTIST_ID = "artist-1"
        const val ARTIST_NAME = "Synthetic Artist"
        const val PLAYLIST_ID = "playlist-1"
        const val GENERATION = "g_1"
        const val NO_GAIN = """{"trackGainDb":null,"trackPeak":null,"albumGainDb":null,"albumPeak":null}"""
        /** The `updatedBy.deviceId` of [WriteHooks.foreignChange]. */
        const val OTHER_DEVICE = "synthetic-other-device"
        const val LIBRARY = """{"id":"lib_1","name":"Music"}"""
        const val ARTIST_REF = """{"id":"$ARTIST_ID","name":"$ARTIST_NAME"}"""
        private val albums = SyntheticLibrary.albums
        /** `sort=name` order: by [sortKey], then id (§5.4). */
        private val albumsByName = albums.sortedWith(compareBy<SyntheticLibrary.Album> { sortKey(it.name) }.thenBy { it.id })

        /** §5.4 letter of a synthetic name: its first character when A–Z, else `#` (the synthetic library is ASCII). */
        fun letterOf(name: String): String = name.first().uppercaseChar().let { if (it in 'A'..'Z') "$it" else "#" }
        /** §4.5 shape: the letter, then a lower-case hex key of the name (ASCII names only in the synthetic library). */
        private fun sortKey(name: String): String = letterOf(name) + name.lowercase().toByteArray().joinToString("") { "%02x".format(it) }
        private fun order(name: String) = """"sortKey":"${sortKey(name)}","letter":"${letterOf(name)}""""

        private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
        private fun problem(status: Int, code: String, current: String? = null) = MockResponse().setResponseCode(status)
            .setHeader("Content-Type", "application/problem+json")
            .setBody("""{"type":"urn:segno:problem:$code","title":"Synthetic","status":$status,"code":"$code"""" +
                (current?.let { ""","current":$it}""" } ?: "}"))
    }
}
