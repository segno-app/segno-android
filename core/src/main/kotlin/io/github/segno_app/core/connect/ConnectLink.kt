package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.DeviceRef
import io.github.segno_app.core.queues.Lease
import io.github.segno_app.core.segno.ResumePoint
import io.github.segno_app.core.segno.epochMs
import io.github.segno_app.core.segno.str
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** One events frame (§2.3, §2.8–§2.10, §11.2), parsed. Frames the phone does not use are [Ignored]. */
sealed interface ConnectEvent {
    data class Hello(val heartbeatMs: Long?) : ConnectEvent
    data object Resync : ConnectEvent
    data class Live(val snapshot: LiveSnapshot, val serverTimeMs: Long?) : ConnectEvent
    data class Command(val command: QueueCommand, val serverTimeMs: Long?) : ConnectEvent
    data class Result(val result: CommandResult) : ConnectEvent
    data class Userdata(val update: UserdataUpdate) : ConnectEvent
    data object LibraryChanged : ConnectEvent
    /** BP-CONN-28: `resume.updated` with the full [point], or `resume.deleted` ([point] null) of an [albumId]. */
    data class ResumeChanged(val albumId: String, val point: ResumePoint?) : ConnectEvent
    data object Ignored : ConnectEvent
}

object ConnectFrames {
    private val json = LiveCommands.json

    /** [text] as its event id (for `since`) and event; a frame that cannot be read is [ConnectEvent.Ignored]. */
    fun parse(text: String): Pair<Long?, ConnectEvent> {
        val env = try { json.parseToJsonElement(text).jsonObject } catch (_: Exception) { return null to ConnectEvent.Ignored }
        val id = env["id"]?.jsonPrimitive?.longOrNull
        val data = env["data"] as? JsonObject ?: JsonObject(emptyMap())
        val serverTime = (env["serverTime"] ?: env["at"])?.jsonPrimitive?.contentOrNull?.let(::epochMs)
        val event = try {
            when (env.str("type")) {
                "hello" -> ConnectEvent.Hello(decode<HelloFrame>(data).heartbeatMs)
                "resync" -> ConnectEvent.Resync
                "live.updated" -> ConnectEvent.Live(decode<LiveSnapshot>(data), serverTime)
                "queue.command" -> command(decode(data))?.let { ConnectEvent.Command(it, serverTime) } ?: ConnectEvent.Ignored
                "command.done", "command.failed" -> decode<DoneFrame>(data).let { d ->
                    d.commandId?.let { ConnectEvent.Result(CommandResult(it, env.str("type") == "command.done", d.reason, d.by)) }
                } ?: ConnectEvent.Ignored
                "userdata.updated" -> decode<UserdataFrame>(data).let { u ->
                    if (u.kind == null || u.id == null) ConnectEvent.Ignored
                    else ConnectEvent.Userdata(UserdataUpdate(u.kind, u.id.substringAfter(':'), u.rating, u.starredAt, u.updatedBy,
                        u.playCount, u.lastPlayedAt, u.lastStartedAt))
                }
                "library.changed" -> ConnectEvent.LibraryChanged
                // Album points only (the index keeps no playlist points).
                "resume.updated", "resume.deleted" -> data.str("targetId")?.takeIf { data.str("kind") == "album" }?.let { album ->
                    ConnectEvent.ResumeChanged(album, if (env.str("type") == "resume.updated") decode<ResumePoint>(data) else null)
                } ?: ConnectEvent.Ignored
                else -> ConnectEvent.Ignored
            }
        } catch (_: Exception) { ConnectEvent.Ignored }
        return id to event
    }

    private inline fun <reified T> decode(data: JsonObject): T = json.decodeFromJsonElement(data)

    private fun command(c: CommandFrame): QueueCommand? = QueueCommand(
        commandId = c.commandId ?: return null, queueId = c.queueId, action = c.action ?: return null, version = c.version,
        index = c.args.index, positionMs = c.args.positionMs, songId = c.args.songId, reason = c.args.reason ?: c.reason,
        leaseId = c.args.leaseId,
        // A lease that cannot be read does not cost the command.
        lease = (c.lease as? JsonObject)?.let { try { decode<Lease>(it) } catch (_: Exception) { null } },
        playback = c.playback?.let { QueueCommand.Playback(it.currentIndex, it.songId, it.positionMs) },
        from = c.from, expiresAtMs = epochMs(c.expiresAt))

    // The `data` of each frame (§2.8–§2.10, §11.2); every member optional, unknown ones ignored.
    @Serializable private class HelloFrame(val heartbeatMs: Long? = null)
    @Serializable private class DoneFrame(val commandId: String? = null, val reason: String? = null, val by: DeviceRef? = null)
    @Serializable private class UserdataFrame(
        val kind: String? = null, val id: String? = null, val rating: Int? = null, val starredAt: String? = null,
        val updatedBy: DeviceRef? = null, val playCount: Int? = null, val lastPlayedAt: String? = null, val lastStartedAt: String? = null)
    @Serializable private class CommandFrame(
        val commandId: String? = null, val queueId: String? = null, val action: String? = null, val version: Long? = null,
        val reason: String? = null, val args: Args = Args(), val playback: Playback? = null, val lease: JsonElement? = null,
        val from: DeviceRef? = null, val expiresAt: String? = null)
    @Serializable private class Args(
        val index: Int? = null, val positionMs: Long? = null, val songId: String? = null, val reason: String? = null,
        val leaseId: String? = null)
    @Serializable private class Playback(val currentIndex: Int? = null, val songId: String? = null, val positionMs: Long? = null)
}

/**
 * The events socket (§2.3, §11.1): open while [setWanted] is true (the app in front or playing), closed otherwise. Resumes
 * with `since`; reconnects at once on [networkChanged], else 1 s doubling to 60 s with jitter. Contact counts as lost
 * when no frame came for 2 × heartbeat (OkHttp's ping fails the socket; [ConnectSink.contactLost] after the wait).
 * Everything runs on [scope] (Main); the socket's callbacks hop there. Never touches the player.
 */
class ConnectLink(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** Opens the socket, or null without a session. */
    private val open: (since: Long?, pingMs: Long, listener: WebSocketListener) -> WebSocket?,
    /** Makes the server reachable first (Tailscale, `TailscaleSwitch.ensure`). */
    private val ensureServer: suspend () -> Unit,
    private val sink: ConnectSink,
    private val log: (String) -> Unit = {},
) {
    private var wanted = false
    private var socket: WebSocket? = null
    private var generation = 0
    private var lastId: Long? = null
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

    /** A default-network change: reconnect at once, the backoff starts again. */
    fun networkChanged() {
        if (!wanted) return
        close(); backoffMs = MIN_BACKOFF_MS; connect()
    }

    /**
     * Sign-out or another session: it starts from scratch (no `since`). Still wanted (one session straight to the next,
     *): open again at once, as [setWanted] would not (the wish did not change). A sign-out needs no quit close: Segno's
     * logout closes the socket and ends the phone's presence itself (§7.9.7).
     */
    fun reset() { close(); lastId = null; if (wanted) { backoffMs = MIN_BACKOFF_MS; connect() } }

    /** Closes the old session's socket without reconnecting; the next [reset] opens the new session. */
    fun detach() { close(); lastId = null }

    /**
     * The app quits (§7.9.16 step 9): after the release, the socket closes with [QUIT_CODE] "quit", so Segno shows this
     * phone gone at once instead of after its reconnect grace (§7.9.7, §11.1). It stays closed until [setWanted] true.
     * Every other close (backgrounding, a network change, a reconnect) is 1000.
     */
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
        if (isOpen) { isOpen = false; sink.dropped() }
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
        id?.let { lastId = maxOf(lastId ?: it, it) }
        if (event is ConnectEvent.Hello) event.heartbeatMs?.let { heartbeatMs = it.coerceIn(5_000L, 120_000L) }
        if (event != ConnectEvent.Ignored) sink.event(event)
    }

    private fun dropped(why: String) {
        log("socket drop $why")
        socket = null; isOpen = false; generation++
        sink.dropped()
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
        /** §11.1: the close of an app quit. */
        const val QUIT_CODE = 4000
        const val QUIT_REASON = "quit"
        private const val JITTER_MS = 250L
    }
}

/** Where the link's frames and contact go (the Connect host). */
interface ConnectSink {
    fun opened()
    fun dropped()
    fun contactLost(lastContactAtMs: Long)
    fun event(event: ConnectEvent)
}
