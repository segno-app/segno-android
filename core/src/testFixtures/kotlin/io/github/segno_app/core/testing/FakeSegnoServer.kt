package io.github.segno_app.core.testing

import java.io.Closeable
import java.net.InetAddress
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer

/**
 * Loopback-only fake Segno server, usable unchanged from JVM and app-process
 * instrumented tests. Credentials below are public synthetic test values, never a real server account.
 */
class FakeSegnoServer(
    private val username: String = "synthetic",
    @Volatile var password: String = "synthetic-password",
    /** How [streamUrl] sends a raw original without Range. */
    val streamMode: StreamMode = StreamMode.CONTENT_LENGTH,
    /**
     * 0: any free port. PF-9b's cold-start test binds a fixed one so a fresh process reaches the saved login's server
     * again; such a fake also pins its account ids (below), so the saved sign-in is the same account.
     */
    private val fixedPort: Int = 0,
    /**
     * ADR-015 §10: the Segno half's `server.id` and `user.id`. Null: the fixed synthetic ids on a [fixedPort]
     * (cold-start tests), else random per instance (one account per fake, so each test has its own `library.db`).
     */
    serverId: String? = null,
    userId: String? = null,
) : Closeable {
    /** The `server.id` this fake answers. */
    val serverId: String = serverId ?: if (fixedPort != 0) FakeSegnoApi.SERVER_ID else java.util.UUID.randomUUID().toString()
    /** The `user.id` this fake answers. */
    val userId: String = userId ?: if (fixedPort != 0) FakeSegnoApi.USER_ID else "u_" + java.util.UUID.randomUUID().toString().take(8)
    /** Runs before every Segno request, with its path after `/api/v1/` (e.g. "auth/login", "songs/track-1/stream"). */
    @Volatile var beforeEndpoint: ((String) -> Unit)? = null
    /** Runs for every Segno request (also the unauthenticated `health`) before it is answered; gets its URL. */
    @Volatile var beforeRequest: ((okhttp3.HttpUrl) -> Unit)? = null
    /**
     * With [listsInIndex] the Segno half's index takes [albumList], [artistList] and [playlistList] (large-library
     * and car list tests); off, the index keeps the synthetic library.
     */
    @Volatile var albumList: List<io.github.segno_app.core.model.Album>? = null
    @Volatile var listsInIndex: Boolean = false
    @Volatile var artistList: List<io.github.segno_app.core.model.Artist>? = null
    /** Synthetic playlist overrides for playlist-page acceptance (`playlist-1`'s song ids); never production library data. */
    @Volatile var playlistEntries: List<io.github.segno_app.core.model.Song>? = null
    @Volatile var playlistName: String = "Synthetic mix"
    @Volatile var playlistList: List<io.github.segno_app.core.model.Playlist>? = null
    @Volatile var playlistDeleted: Boolean = false
    /** > 0: `playlist-1` holds this many generated songs `pl-N`. */
    @Volatile var stressPlaylistSize: Int = 0
    @Volatile private var offline = false
    /** Every request is answered 503 until [goOnline] (an outage); the open events sockets break. */
    fun goOffline() {
        // Taken under the lock that registers them, so a socket accepted meanwhile is either broken here or refused.
        val open = synchronized(eventConnections) { offline = true; eventConnections.toList().also { eventConnections.clear() } }
        open.forEach { runCatching { it.close() } }
    }
    fun goOnline() { synchronized(eventConnections) { offline = false } }
    data class Rating(val id: String, val rating: Int)
    val ratings = java.util.concurrent.CopyOnWriteArrayList<Rating>()
    /** Song ids added and entry indexes removed. */
    val playlistAdditions = java.util.concurrent.CopyOnWriteArrayList<String>()
    val playlistRemovals = java.util.concurrent.CopyOnWriteArrayList<Int>()
    /** The default `playlist-1` (one song from each of the first two albums). */
    private val defaultPlaylist = java.util.concurrent.CopyOnWriteArrayList(listOf(0, 1))
    /** Song ids of `playlist-1` now, in order (default playlist or [playlistEntries]). */
    val playlistSongIds: List<String> get() = playlistEntries?.map { it.id }
        ?: if (stressPlaylistSize > 0) (0 until stressPlaylistSize).map { "pl-$it" }   // the Segno playlist too
        else defaultPlaylist.map { SyntheticLibrary.albums[it].tracks[0].id }
    data class CreatedPlaylist(val name: String, val ids: List<String>)
    val createdPlaylists = java.util.concurrent.CopyOnWriteArrayList<CreatedPlaylist>()
    @Volatile var failRatings = false
    @Volatile var failPlaylistCreation = false

    /** Answers the next conditional playlist write as if another device had changed the playlist first (a foreign `409`). */
    @Volatile var foreignPlaylistChange = false

    /**
     * The test media endpoint (`GET /test/stream?id=…&format=raw|opus[&offsetMs=…][&download=1]`, no credentials) that
     * [UrlMedia] points the playback and cache tests at. The knobs below shape its answers.
     */
    val streamUrl: String get() = baseUrl + "test/stream"
    @Volatile var beforeStream: ((String) -> Unit)? = null
    @Volatile var streamOverrides: Map<String, Pair<ByteArray, String>> = emptyMap()
    @Volatile var streamAliases: Map<String, String> = emptyMap()
    /** [streamOverrides] ids served chunked without a length and ignoring Range (an unseekable fresh transcode). */
    @Volatile var chunkedOverrides: Set<String> = emptySet()
    @Volatile var rejectOpus = false
    /** CA-2: every stream request (song, requested format, Range header), and a server that ignores Range. */
    data class StreamRequest(val id: String, val format: String?, val range: String?, val offsetMs: String? = null)
    /**
     * An Opus stream asked with `offsetMs` (Segno §6.1, see [UrlMedia.of]): (song id, ms) → the transcode
     * started there, served like a fresh transcode (chunked, no length, Range ignored). An offset not listed here is
     * ignored (the whole override).
     */
    @Volatile var offsetStreams: Map<Pair<String, Long>, ByteArray> = emptyMap()
    val streamRequests = java.util.concurrent.CopyOnWriteArrayList<StreamRequest>()
    @Volatile var ignoreRange = false
    /** BAT-1b: an ETag per [streamOverrides] song id, and a server that does not look at If-Range. */
    @Volatile var streamEtags: Map<String, String> = emptyMap()
    @Volatile var ignoreIfRange = false
    /** > 0: stream bodies arrive at this many bytes per 100 ms, so a download can be caught in flight. */
    @Volatile var streamThrottleBytes = 0L
    enum class StreamMode { CONTENT_LENGTH, CHUNKED, CLOSE_DELIMITED }

    /** The Segno half's streams, downloads and media `features` (knobs and the request log). */
    val segnoMedia = FakeSegnoMedia()
    /**
     * The Segno half's queues and leases (§7), over the synthetic library's songs. `level` null (default): `queues`
     * and `leases` are not listed and the queue paths answer `404`, except a Connect holder's.
     * Segno Connect (§7.9, `live/command`, `live/edit`, `GET /live`, `GET /events`) is always on, as on Segno.
     */
    val segnoQueues = FakeSegnoQueues().apply {
        level = null
        SyntheticLibrary.albums.forEach { album -> album.tracks.forEach { t ->
            songs[t.id] = FakeSegnoQueues.Song(t.id, t.title, album.id, album.name, t.sourceFrames * 1000L / 44_100)
        } }
    }
    private val segno = FakeSegnoApi(username, { password }, { playlistName }, { playlistSongIds },
        { albumList.takeIf { listsInIndex } }, { artistList.takeIf { listsInIndex } }, { playlistList.takeIf { listsInIndex } },
        // Segno's writes land in the records the older device tests check.
        object : FakeSegnoApi.WriteHooks() {
            override fun rated(albumId: String, rating: Int): Boolean {
                if (failRatings) return false
                ratings += Rating(albumId, rating); return true
            }
            override fun created(name: String, songIds: List<String>): Boolean {
                if (failPlaylistCreation) return false
                createdPlaylists += CreatedPlaylist(name, songIds); return true
            }
            override fun appended(playlistId: String, songIds: List<String>) { playlistAdditions += songIds }
            override fun removed(playlistId: String, index: Int) { playlistRemovals += index }
            override fun renamed(playlistId: String, name: String) { if (playlistId == "playlist-1") playlistName = name }
            override fun deleted(playlistId: String) { if (playlistId == "playlist-1") playlistDeleted = true }
            override fun foreignChange(): Boolean = foreignPlaylistChange.also { foreignPlaylistChange = false }
        }, segnoMedia, this.serverId, this.userId, segnoQueues)

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = respond(request)
        }
        serverSocketFactory = Connections()
    }

    /**
     * An outage breaks the open events sockets as a dead link does (no close frame; the app sees a failure). A
     * connection is served on one thread, so the socket the thread last read from is the one a request came on.
     */
    private val reading = ThreadLocal<java.net.Socket>()
    /** The connections of accepted `/events` upgrades (guarded by itself, together with [offline]); a closed one leaves. */
    private val eventConnections = HashSet<java.net.Socket>()

    private inner class Connections : javax.net.ServerSocketFactory() {
        override fun createServerSocket(): java.net.ServerSocket = object : java.net.ServerSocket() {
            override fun accept(): java.net.Socket = Connection().also { implAccept(it) }
        }
        override fun createServerSocket(port: Int) = createServerSocket().apply { bind(java.net.InetSocketAddress(port)) }
        override fun createServerSocket(port: Int, backlog: Int) = createServerSocket().apply { bind(java.net.InetSocketAddress(port), backlog) }
        override fun createServerSocket(port: Int, backlog: Int, address: InetAddress?) =
            createServerSocket().apply { bind(java.net.InetSocketAddress(address, port), backlog) }
    }

    private inner class Connection : java.net.Socket() {
        override fun close() {
            // A closed socket is no longer broken by an outage, and a pooled thread keeps no server alive.
            synchronized(eventConnections) { eventConnections.remove(this) }
            if (reading.get() === this) reading.remove()
            super.close()
        }
        override fun getInputStream(): java.io.InputStream {
            val raw = super.getInputStream()
            return object : java.io.FilterInputStream(raw) {
                override fun read(): Int { reading.set(this@Connection); return super.read() }
                override fun read(b: ByteArray, off: Int, len: Int): Int { reading.set(this@Connection); return super.read(b, off, len) }
            }
        }
    }

    init { server.start(InetAddress.getByName("127.0.0.1"), fixedPort) }

    /** Server origin, as a user would enter it. */
    val baseUrl: String get() = "http://127.0.0.1:${server.port}/"
    /** Loopback port. */
    val port: Int get() = server.port
    /** The sign-in server check's requests without any credentials (`GET /api/v1/health`). */
    val anonymousPings = java.util.concurrent.atomic.AtomicInteger()

    override fun close() {
        // Open events sockets would keep their threads (and the shutdown) waiting.
        synchronized(eventConnections) { eventConnections.toList().also { eventConnections.clear() } }.forEach { runCatching { it.close() } }
        server.shutdown()
    }
    /** The server forgets every device token (the account's sign-in expired); see [FakeSegnoApi.revokeTokens]. */
    fun revokeTokens() = segno.revokeTokens()

    private fun stream(url: okhttp3.HttpUrl, request: RecordedRequest): MockResponse {
        val wanted = url.queryParameter("id")
        url.queryParameter("offsetMs")?.toLongOrNull()?.takeIf { url.queryParameter("format") == "opus" }?.let { ms ->
            offsetStreams[wanted.orEmpty() to ms]?.let { bytes ->
                return MockResponse().setHeader("Content-Type", "audio/ogg").setChunkedBody(Buffer().write(bytes), 1024)
            }
        }
        streamOverrides[wanted]?.let { (bytes, type) ->
            // MP-2: like a fresh transcode: chunked, no length, Range ignored (the stream cannot be seeked).
            if (wanted in chunkedOverrides) return MockResponse().setHeader("Content-Type", type).setChunkedBody(Buffer().write(bytes), 1024)
            val etag = streamEtags[wanted]
            // A validator that no longer matches (If-Range) is answered with the whole file, as a real server does.
            val changed = etag != null && !ignoreIfRange && request.getHeader("If-Range")?.let { it != etag } == true
            val response = request.getHeader("Range")?.takeUnless { ignoreRange || changed }?.let { range(bytes, type, it) }
                ?: binary(bytes, type).setHeader("Accept-Ranges", "bytes")
            return if (etag != null) response.setHeader("ETag", etag) else response
        }
        val track = SyntheticLibrary.albums.flatMap { it.tracks }
            .find { it.id == (streamAliases[wanted] ?: if (wanted?.startsWith("pl-") == true) "track-1" else wanted) }
            // A download (UrlMedia.DOWNLOAD) of a song the server lacks is a plain 404, as Segno's (§2.3).
            ?: return MockResponse().setResponseCode(404)
        val opus = url.queryParameter("format") == "opus"
        if (opus && rejectOpus) return MockResponse().setResponseCode(415)
        val bytes = track.bytes(if (opus) "opus" else "raw")
        val type = if (opus) "audio/ogg" else "audio/flac"
        return if (!opus && request.getHeader("Range") != null && !ignoreRange) {
            range(bytes, type, request.getHeader("Range")!!)
        } else {
            // An Opus download (UrlMedia.DOWNLOAD) is complete with its length, as Segno's /download (§6.4).
            val mode = if (opus && url.queryParameter("download") == null) StreamMode.CHUNKED else if (opus) StreamMode.CONTENT_LENGTH else streamMode
            when (mode) {
                StreamMode.CONTENT_LENGTH -> binary(bytes, type).setHeader("Accept-Ranges", "bytes")
                StreamMode.CHUNKED -> MockResponse().setHeader("Content-Type", type)
                    .setChunkedBody(Buffer().write(bytes), 1024)
                StreamMode.CLOSE_DELIMITED -> binary(bytes, type)
                    .removeHeader("Content-Length").setHeader("Connection", "close")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
            }
        }
    }


    private fun respond(request: RecordedRequest): MockResponse {
        // The connection this request came on; the thread keeps no reference to it.
        val socket = reading.get().also { reading.remove() }
        val requestUrl = request.requestUrl ?: return MockResponse().setResponseCode(400)
        if (requestUrl.encodedPath == "/test/stream") {
            streamRequests += StreamRequest(requestUrl.queryParameter("id").orEmpty(), requestUrl.queryParameter("format"),
                request.getHeader("Range"), requestUrl.queryParameter("offsetMs"))
            beforeStream?.invoke(requestUrl.queryParameter("id").orEmpty())
            if (offline) return MockResponse().setResponseCode(503)
            return stream(requestUrl, request).apply {
                if (streamThrottleBytes > 0) throttleBody(streamThrottleBytes, 100, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }
        if (offline) return MockResponse().setResponseCode(503)
        // The sign-in server check probes Segno's unauthenticated `GET /api/v1/health` (§3.6); [beforeRequest] sees it.
        if (requestUrl.encodedPath == "/api/v1/health") {
            beforeRequest?.invoke(requestUrl)
            anonymousPings.incrementAndGet()
            return MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"status":"ok","serverTime":"2026-11-08T10:15:30.123Z"}""")
        }
        // Segno's sign-in, identity, library and media endpoints. The hooks see them as paths without the
        // prefix, e.g. "auth/login" (the sign-in request); anything else is a 404.
        if (!requestUrl.encodedPath.startsWith("/api/v1/")) return MockResponse().setResponseCode(404)
        beforeRequest?.invoke(requestUrl)
        beforeEndpoint?.invoke(requestUrl.encodedPath.removePrefix("/api/v1/"))
        // A request a hook parked across goOffline() gets the outage.
        if (offline) return MockResponse().setResponseCode(503)
        val answer = segno.answer(requestUrl, request)
        // An accepted events upgrade (not a 401) is registered, unless the outage began meanwhile.
        if (requestUrl.encodedPath == "/api/v1/events" && answer.webSocketListener != null && socket != null) {
            val registered = synchronized(eventConnections) { !offline && eventConnections.add(socket) }
            if (!registered) return MockResponse().setResponseCode(503)
        }
        return answer
    }

    private fun range(bytes: ByteArray, type: String, header: String): MockResponse {
        val match = Regex("bytes=(\\d*)-(\\d*)").matchEntire(header)
        val first = match?.groupValues?.get(1).orEmpty()
        val last = match?.groupValues?.get(2).orEmpty()
        val start = if (first.isEmpty()) {
            (bytes.size.toLong() - (last.toLongOrNull() ?: 0)).coerceAtLeast(0)
        } else first.toLongOrNull() ?: -1
        val end = if (first.isEmpty() || last.isEmpty()) bytes.lastIndex.toLong()
            else (last.toLongOrNull() ?: -1).coerceAtMost(bytes.lastIndex.toLong())
        if (match == null || (first.isEmpty() && last.isEmpty()) ||
            start !in 0L..bytes.lastIndex.toLong() || end < start
        ) return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${bytes.size}")
        return binary(bytes.copyOfRange(start.toInt(), end.toInt() + 1), type)
            .setResponseCode(206).setHeader("Accept-Ranges", "bytes")
            .setHeader("Content-Range", "bytes $start-$end/${bytes.size}")
    }

    private fun binary(bytes: ByteArray, type: String) = MockResponse()
        .setHeader("Content-Type", type).setBody(Buffer().write(bytes))

    companion object {
        /** [count] synthetic albums `gen-N` with deterministic, varied names (digits, symbols, accents, non-Latin, "The ..."). */
        fun generatedAlbums(count: Int): List<io.github.segno_app.core.model.Album> = (0 until count).map { i ->
            io.github.segno_app.core.model.Album(id = "gen-$i", name = generatedName(i, "Album"), artist = "Synthetic Artist", coverId = "gen-$i")
        }

        fun generatedArtists(count: Int): List<io.github.segno_app.core.model.Artist> = (0 until count).map { i ->
            io.github.segno_app.core.model.Artist(id = "gen-artist-$i", name = generatedName(i, "Artist"), albumCount = 1)
        }

        private val prefixes = listOf("Alpha", "Bravo", "Charlie", "Delta", "Echo", "Foxtrot", "Golf", "Hotel", "India", "Juliet", "Kilo",
            "Lima", "Mike", "November", "Oscar", "Papa", "Quebec", "Romeo", "Sierra", "Tango", "Uniform", "Victor", "Whiskey", "Xray",
            "Yankee", "Zulu", "The Moon", "\u00c9clair", "\u00d8st", "\u65e5\u672c", "7 Seas", "!Bang")

        private fun generatedName(i: Int, kind: String) = "${prefixes[(i * 7) % prefixes.size]} $kind $i"
    }
}
