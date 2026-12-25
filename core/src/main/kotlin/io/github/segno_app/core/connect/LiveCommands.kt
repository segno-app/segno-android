package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.DeviceRef
import io.github.segno_app.core.queues.Lease
import io.github.segno_app.core.queues.SegnoQueue
import io.github.segno_app.core.segno.SegnoClient
import io.github.segno_app.core.segno.jsonIds
import io.github.segno_app.core.segno.str
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** The two Connect calls [LiveCommands] makes; [SegnoClient] implements them (tests use a fake). */
interface ConnectTransport {
    suspend fun get(vararg segments: String): SegnoClient.ConnectAnswer
    /** [once]: never sent again by itself, because a second arrival would add or skip again. */
    suspend fun post(body: JsonObject, vararg segments: String, once: Boolean = false): SegnoClient.ConnectAnswer
}

fun SegnoClient.connectTransport(): ConnectTransport = object : ConnectTransport {
    override suspend fun get(vararg segments: String) = connectGet(*segments)
    override suspend fun post(body: JsonObject, vararg segments: String, once: Boolean) = connectPost(body, *segments, once = once)
}

/**
 * Segno Connect §2.5–§2.7, §2.15: every control this device sends, and its answer as one [Outcome]. No client lease
 * call, no item write, no queue create: Segno decides where things play and grants leases in the answers. Each call
 * is logged with its outcome (lesson: log every write from day one).
 */
class LiveCommands(
    private val transport: ConnectTransport,
    private val log: (String) -> Unit = {},
    private val newId: () -> String = { java.util.UUID.randomUUID().toString() },
) {
    // ---- §2.3 ----

    /** `GET /live`; null without an answer. */
    suspend fun live(): LiveSnapshot? = try {
        transport.get("live").takeIf { it.status == 200 }?.let { json.decodeFromString(LiveSnapshot.serializer(), it.body) }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    // ---- §2.5 commands ----

    /** [here]: an explicit "play on this device" (`target: "here"`, the car). */
    suspend fun play(here: Boolean = false) = command(PLAY) { here(here) }
    suspend fun pause() = command("pause")
    suspend fun next() = command("next")
    suspend fun previous() = command("previous")
    suspend fun seek(positionMs: Long) = command("seek") { put("positionMs", positionMs.coerceAtLeast(0)) }
    suspend fun jump(index: Int, songId: String?, positionMs: Long? = null) = command("jump") {
        put("index", index); songId?.let { put("songId", it) }; positionMs?.let { put("positionMs", it) } }

    suspend fun loadAlbum(albumId: String, index: Int = 0, here: Boolean = false) =
        command(LOAD) { put("albumId", albumId); put("index", index); here(here) }
    suspend fun loadPlaylist(playlistId: String, index: Int = 0, here: Boolean = false) =
        command(LOAD) { put("playlistId", playlistId); put("index", index); here(here) }
    /** No songs: not sent (Segno answers `400 empty_queue`); the same refusal without a [Outcome.commandId]. */
    suspend fun loadSongs(songIds: List<String>, index: Int = 0, name: String? = null, here: Boolean = false, positionMs: Long? = null): Outcome =
        if (songIds.isEmpty()) Outcome.Failed(null, 400, EMPTY_QUEUE).also { log("load without songs: not sent") } else command(LOAD) { put("songIds", jsonIds(songIds)); put("index", index); positionMs?.let { put("positionMs", it.coerceAtLeast(0)) }
            name?.let { put("name", it) }; here(here) }
    /** §2.15 the artist menu: [order] `discography` | `newest` | `best`. */
    suspend fun loadArtist(artistId: String, order: String, here: Boolean = false) =
        command(LOAD) { put("artistId", artistId); put("order", order); here(here) }
    suspend fun loadStation(stationId: String, here: Boolean = false) = command(LOAD) { put("stationId", stationId); here(here) }

    /** Clear / New queue: an empty live queue (no Undo; `switch` back is the undo). */
    suspend fun newQueue(name: String? = null) = command("new") { name?.let { put("name", it) } }
    suspend fun switch(queueId: String, index: Int? = null, positionMs: Long? = null, here: Boolean = false) = command("switch") {
        put("queueId", queueId); index?.let { put("index", it) }; positionMs?.let { put("positionMs", it) }; here(here) }

    suspend fun skipAlbum() = command("skipAlbum")
    suspend fun dislike(albumId: String? = null) = command("dislike") { albumId?.let { put("albumId", it) } }
    suspend fun shuffle(on: Boolean) = command("shuffle") { put("on", on) }
    /** [mode] `off` | `all` | `one`. */
    suspend fun repeat(mode: String) = command("repeat") { put("mode", mode) }

    // ---- §2.6 edits (with the index guards) ----

    suspend fun append(songIds: List<String>) = edit("append") { put("songIds", jsonIds(songIds)) }
    suspend fun playNext(songIds: List<String>) = edit("playNext") { put("songIds", jsonIds(songIds)) }
    suspend fun insert(songIds: List<String>, at: Int) = edit("insert") { put("songIds", jsonIds(songIds)); put("at", at) }
    /** [indices] in the list before the edit, [songIds] the songs at them (guard: `409 index_mismatch` with `current`). */
    suspend fun remove(indices: List<Int>, songIds: List<String>) = edit("remove") {
        put("indices", JsonArray(indices.map(::JsonPrimitive))); put("songIds", jsonIds(songIds)) }
    suspend fun move(from: Int, at: Int, songId: String) = edit("move") { put("from", from); put("at", at); put("songId", songId) }
    /**
     * §7.9.6 group move (BP-CONN-24): the items at [indices] (the list before the edit) move as one block, in list order,
     * the first ending up at [at]; one change, so a refusal moves nothing. [songIds]: the songs at them (the guard).
     */
    suspend fun moveGroup(indices: List<Int>, at: Int, songIds: List<String>) = edit("move") {
        put("indices", JsonArray(indices.map(::JsonPrimitive))); put("at", at); put("songIds", jsonIds(songIds)) }

    // ---- §2.7, §2.15 ----

    /** The output menu: [toDeviceId] this device = Play here (`play_here`), another online one = `sent`. */
    suspend fun transfer(toDeviceId: String) = call("live", "transfer", label = "transfer") { put("toDeviceId", toDeviceId) }

    /** `POST /live/save-as-playlist {name}`: the new playlist's id, or null. */
    suspend fun saveAsPlaylist(name: String): String? = try {
        val answer = transport.post(buildJsonObject { put("name", name) }, "live", "save-as-playlist", once = true)
        log("save-as-playlist -> ${answer.status}")
        if (answer.status in 200..299) json.parseToJsonElement(answer.body).jsonObject["id"]?.jsonPrimitive?.contentOrNull else null
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    // ---- mapping ----

    private suspend fun command(action: String, fields: JsonObjectBuilder.() -> Unit = {}) =
        call("live", "command", label = action) { put("action", action); fields() }

    private suspend fun edit(op: String, fields: JsonObjectBuilder.() -> Unit) =
        call("live", "edit", label = "edit $op") { put("op", op); fields() }

    /**
     * The last [RECENT] commands and edits this device sent (their labels, oldest first): device tests check them (main20).
     * Never empty again once one was sent: T2 reads it as "a command went out here".
     */
    val recent: List<String> get() = synchronized(sent) { sent.toList() }
    private val sent = ArrayDeque<String>()

    private suspend fun call(vararg segments: String, label: String, fields: JsonObjectBuilder.() -> Unit): Outcome {
        synchronized(sent) { sent.addLast(label); if (sent.size > RECENT) sent.removeFirst() }
        val commandId = newId()
        val body = buildJsonObject { fields(); put("commandId", commandId) }
        val outcome = try { map(commandId, transport.post(body, *segments, once = label in ONCE)) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { Outcome.Failed(commandId, 0, null) }
        log("$label ${commandId.take(8)} -> ${describe(outcome)}")
        return outcome
    }

    private fun describe(o: Outcome): String = when (o) {
        is Outcome.Sent -> "sent"
        is Outcome.PlayHere -> "play_here queue=${o.queue.id}"
        is Outcome.Applied -> "applied"
        is Outcome.Failed -> "failed ${o.status} ${o.code ?: ""}${if (o.current != null) " (current v${o.current.version})" else ""}"
    }

    private fun JsonObjectBuilder.here(here: Boolean) { if (here) put("target", "here") }

    companion object {
        private const val RECENT = 32
        /**
         * The calls (by label) whose second arrival adds or skips again. The others end in the same place or are refused by
         * their index guard, and a lost `play` or `load` answer starts the offline fallback: the HTTP client may resend them.
         */
        private val ONCE = setOf("next", "previous", "new", "skipAlbum", "edit append", "edit playNext", "edit insert")
        private const val PLAY = "play"
        private const val LOAD = "load"
        const val EMPTY_QUEUE = "empty_queue"
        internal val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false; isLenient = true }

        /** One answer as an [Outcome] (§2.5): `202`/`200` by its `outcome`, any other status as a refusal. */
        fun map(commandId: String, answer: SegnoClient.ConnectAnswer): Outcome {
            val obj = try { json.parseToJsonElement(answer.body) as? JsonObject } catch (_: Exception) { null }
            if (answer.status in 200..299) {
                val queue = obj?.get("queue")?.let(::queueOf)
                val target = (obj?.get("target") as? JsonObject)?.let { DeviceRef(it.str("deviceId"), it.str("deviceName")) }
                return when (obj?.str("outcome")) {
                    "play_here" -> {
                        val lease = (obj["lease"] as? JsonObject)?.let { decode(Lease.serializer(), it) }
                        if (lease?.leaseId != null && queue != null) Outcome.PlayHere(commandId, lease, queue)
                        else Outcome.Failed(commandId, answer.status, "bad_answer")
                    }
                    "sent" -> Outcome.Sent(commandId, target, queue)
                    "applied" -> Outcome.Applied(commandId, queue)
                    // An answer without `outcome` (save-as-playlist, an edit nobody needs to act on): nothing to do.
                    else -> Outcome.Applied(commandId, queue)
                }
            }
            // `current` is a full Queue unless `currentKind` says otherwise (a resume point's conflict, §2.4).
            val current = obj?.takeIf { it.str("currentKind").let { k -> k == null || k == "queue" } }?.get("current")?.let(::queueOf)
            return Outcome.Failed(commandId, answer.status, obj?.str("code"), current)
        }

        private fun queueOf(e: JsonElement): SegnoQueue? = (e as? JsonObject)?.let { decode(SegnoQueue.serializer(), it) }
        private fun <T> decode(strategy: kotlinx.serialization.DeserializationStrategy<T>, e: JsonObject): T? =
            try { json.decodeFromJsonElement(strategy, e) } catch (_: Exception) { null }
    }
}
