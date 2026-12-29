package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.DeviceRef
import io.github.segno_app.core.segno.ResumePoint
import io.github.segno_app.core.segno.epochMs
import io.github.segno_app.core.segno.str
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Parsed Connect v2 WebSocket side-channel events. Playback frames also pass raw to `segno-core`. */
sealed interface ConnectEvent {
    data class Hello(val heartbeatMs: Long?, val deviceId: String? = null, val liveRevision: Long = 0) : ConnectEvent
    data object Resync : ConnectEvent
    data class Live(val snapshot: LiveSnapshot, val serverTimeMs: Long?) : ConnectEvent
    data class Userdata(val update: UserdataUpdate) : ConnectEvent
    data object LibraryChanged : ConnectEvent
    data class ResumeChanged(val albumId: String, val point: ResumePoint?) : ConnectEvent
    data object Ignored : ConnectEvent
}

object ConnectFrames {
    private val json = LiveCommands.json

    /** Parses [text] into its string event ID (for `since`) and [ConnectEvent]. */
    fun parse(text: String): Pair<String?, ConnectEvent> {
        val env = try { json.parseToJsonElement(text).jsonObject } catch (_: Exception) { return null to ConnectEvent.Ignored }
        val id = env["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
        val data = env["data"] as? JsonObject ?: JsonObject(emptyMap())
        val serverTime = (env["serverTime"] ?: env["at"])?.jsonPrimitive?.contentOrNull?.let(::epochMs)
        val event = try {
            when (env.str("type")) {
                "hello" -> decode<HelloFrame>(data).let { ConnectEvent.Hello(it.heartbeatMs, it.deviceId, it.liveRevision ?: 0L) }
                "resync" -> ConnectEvent.Resync
                "live.updated" -> {
                    // Connect v2 wraps `live` inside `data.live`; also tolerate unwrapped snapshot objects.
                    val liveObj = (data["live"] as? JsonObject) ?: data
                    val snap = decode<LiveSnapshot>(liveObj)
                    val rev = (data["liveRevision"] as? JsonPrimitive)?.longOrNull ?: snap.liveRevision
                    val hydrated = snap.copy(liveRevision = rev, queue = snap.queue?.hydrate())
                    ConnectEvent.Live(hydrated, serverTime)
                }
                "userdata.updated" -> decode<UserdataFrame>(data).let { u ->
                    if (u.kind == null || u.id == null) ConnectEvent.Ignored
                    else ConnectEvent.Userdata(
                        UserdataUpdate(
                            kind = u.kind,
                            id = u.id.substringAfter(':'),
                            rating = u.rating,
                            by = u.updatedBy,
                            playCount = u.playCount,
                            lastPlayedAt = u.lastPlayedAt,
                            lastStartedAt = u.lastStartedAt,
                        )
                    )
                }
                "library.changed" -> ConnectEvent.LibraryChanged
                "resume.updated", "resume.deleted" -> data.str("targetId")?.takeIf { data.str("kind") == "album" }?.let { album ->
                    ConnectEvent.ResumeChanged(album, if (env.str("type") == "resume.updated") decode<ResumePoint>(data) else null)
                } ?: ConnectEvent.Ignored
                else -> ConnectEvent.Ignored
            }
        } catch (_: Exception) { ConnectEvent.Ignored }
        return id to event
    }

    private inline fun <reified T> decode(data: JsonObject): T = json.decodeFromJsonElement(data)

    @Serializable private class HelloFrame(
        val heartbeatMs: Long? = null,
        val deviceId: String? = null,
        val liveRevision: Long? = null,
    )
    @Serializable private class UserdataFrame(
        val kind: String? = null,
        val id: String? = null,
        val rating: Int? = null,
        val updatedBy: DeviceRef? = null,
        val playCount: Int? = null,
        val lastPlayedAt: String? = null,
        val lastStartedAt: String? = null,
    )
}

/**
 * Connect v2 WebSocket link (`GET /api/v1/events?since=<string>`): open while [setWanted] is true,
 * reconnects immediately on [networkChanged], else 1 s doubling to 60 s with jitter.
 */
class ConnectLink(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** Opens the socket, or null without a session. */
    private val open: (since: String?, pingMs: Long, listener: WebSocketListener) -> WebSocket?,
    /** Makes the server reachable first (e.g. Tailscale). */
    private val ensureServer: suspend () -> Unit,
    private val sink: ConnectSink,
    private val log: (String) -> Unit = {},
) {
    private var wanted = false
    private var socket: WebSocket? = null
    private var generation = 0
    private var lastId: String? = null
    private var heartbeatMs = DEFAULT_HEARTBEAT_MS
    private var backoffMs = MIN_BACKOFF_MS
    private var lastContact = 0L
    private var job: Job? = null
    private var lostTimer: Job? = null
    @Volatile var isOpen = false
        private set

    fun setWanted(value: Boolean) {
        if (value == wanted) return
        wanted = value
        log("socket ${if (value) "wanted" else "not wanted"}")
        if (value) { backoffMs = MIN_BACKOFF_MS; connect() } else close()
    }

    fun networkChanged() {
        if (!wanted) return
        close(); backoffMs = MIN_BACKOFF_MS; connect()
    }

    fun reset() { close(); lastId = null; if (wanted) { backoffMs = MIN_BACKOFF_MS; connect() } }

    fun detach() { close(); lastId = null }

    fun quit() {
        log("socket quit")
        wanted = false
        close(QUIT_CODE, QUIT_REASON)
    }

    private fun connect() {
        job?.cancel()
        val gen = ++generation
        job = scope.launch {
            ensureServer()
            if (gen != generation || !wanted) return@launch
            socket = open(lastId, heartbeatMs, Listener(gen))
            if (socket == null) log("socket: no session")
        }
    }

    private fun close(code: Int = 1000, reason: String? = null) {
        generation++
        job?.cancel(); lostTimer?.cancel()
        socket?.close(code, reason); socket = null
        if (isOpen) { isOpen = false; sink.dropped(explicitQuit = code == QUIT_CODE) }
    }

    private inner class Listener(private val gen: Int) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { scope.launch { if (gen == generation) opened() } }
        override fun onMessage(webSocket: WebSocket, text: String) { scope.launch { if (gen == generation) frame(text) } }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { scope.launch { if (gen == generation) dropped("closed $code") } }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            scope.launch { if (gen == generation) dropped("failure ${t.javaClass.simpleName} ${response?.code ?: ""}".trim()) }
        }
    }

    private fun opened() {
        log("socket open since=$lastId")
        isOpen = true; backoffMs = MIN_BACKOFF_MS; lastContact = clock(); lostTimer?.cancel()
        sink.opened()
    }

    private fun frame(text: String) {
        lastContact = clock()
        val (id, event) = ConnectFrames.parse(text)
        if (id != null) lastId = id
        if (event is ConnectEvent.Hello) event.heartbeatMs?.let { heartbeatMs = it.coerceIn(5_000L, 120_000L) }
        sink.rawFrame(text)
        if (event != ConnectEvent.Ignored) sink.event(event)
    }

    private fun dropped(why: String) {
        log("socket drop $why")
        socket = null; isOpen = false; generation++
        sink.dropped(explicitQuit = false)
        val since = lastContact
        lostTimer?.cancel()
        lostTimer = scope.launch {
            delay((2 * heartbeatMs - (clock() - since)).coerceAtLeast(0))
            if (!isOpen) sink.contactLost(since)
        }
        if (!wanted) return
        val wait = backoffMs + (0..JITTER_MS).random()
        backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        val gen = generation
        job = scope.launch { delay(wait); if (gen == generation && wanted) connect() }
    }

    companion object {
        const val MIN_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 60_000L
        const val DEFAULT_HEARTBEAT_MS = 25_000L
        const val QUIT_CODE = 4000
        const val QUIT_REASON = "quit"
        private const val JITTER_MS = 250L
    }
}

/** Where the link's frames and contact go (the Connect host). */
interface ConnectSink {
    fun opened()
    fun dropped(explicitQuit: Boolean = false)
    fun contactLost(lastContactAtMs: Long)
    fun rawFrame(text: String) {}
    fun event(event: ConnectEvent)
}
