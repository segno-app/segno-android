package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.SegnoQueue
import io.github.segno_app.core.segno.SegnoClient
import io.github.segno_app.core.segno.jsonIds
import io.github.segno_app.core.segno.str
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

/** Connect v2 HTTP transport implemented by [SegnoClient] (tests supply a fake). */
interface ConnectTransport {
    suspend fun get(vararg segments: String): SegnoClient.ConnectAnswer
    suspend fun post(bodyJson: String, vararg segments: String, once: Boolean = false): SegnoClient.ConnectAnswer
    suspend fun patch(bodyJson: String, vararg segments: String): SegnoClient.ConnectAnswer
    suspend fun queueWithSongs(queueId: String): Pair<SegnoClient.ConnectAnswer, io.github.segno_app.core.queues.QueueWithSongs?>
    suspend fun plays(bodyJson: String): SegnoClient.ConnectAnswer
}

fun SegnoClient.connectTransport(): ConnectTransport = object : ConnectTransport {
    override suspend fun get(vararg segments: String) = connectGet(*segments)
    override suspend fun post(bodyJson: String, vararg segments: String, once: Boolean) = connectPostRaw(bodyJson, *segments, once = once)
    override suspend fun patch(bodyJson: String, vararg segments: String) = connectPatchRaw(bodyJson, *segments)
    override suspend fun queueWithSongs(queueId: String) = connectQueueWithSongs(queueId)
    override suspend fun plays(bodyJson: String) = connectPlays(bodyJson)
}

/**
 * Connect v2 command builder and dispatcher.
 *
 * Every control, transfer, and queue edit goes through unified `POST /api/v1/live/command`.
 * When [dispatch] is wired to [ConnectMachine.press], every command passes through `segno-core`
 * (serializing HTTP mutations, applying mobile offline fallback, and updating live state).
 */
class LiveCommands(
    private val transport: ConnectTransport,
    private val log: (String) -> Unit = {},
    private val dispatch: (suspend (label: String, bodyJson: String, once: Boolean) -> Outcome)? = null,
) {
    /** `GET /api/v1/live`; null without a 200 answer. */
    suspend fun live(): LiveSnapshot? = try {
        transport.get("live").takeIf { it.status == 200 }?.let {
            val snap = json.decodeFromString(LiveSnapshot.serializer(), it.body)
            snap.copy(queue = snap.queue?.hydrate())
        }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    // ---- Playback controls ----

    suspend fun play(here: Boolean = false) = command("play") { targetHere(here) }
    suspend fun pause() = command("pause")
    suspend fun next() = command("next")
    suspend fun previous() = command("previous")
    suspend fun seek(positionMs: Long) = command("seek") { put("positionMs", positionMs.coerceAtLeast(0)) }

    suspend fun jump(
        index: Int,
        songId: String?,
        positionMs: Long? = null,
        entryId: String? = null,
        here: Boolean = false,
    ) = command("jump") {
        entryId?.let { put("entryId", it) }
        put("index", index)
        songId?.let { put("songId", it) }
        positionMs?.let { put("positionMs", it.coerceAtLeast(0)) }
        targetHere(here)
    }

    // ---- Loading / switching / queues ----

    suspend fun loadAlbum(albumId: String, index: Int = 0, here: Boolean = false) =
        command("load") { put("albumId", albumId); put("index", index); targetHere(here) }

    suspend fun loadPlaylist(playlistId: String, index: Int = 0, here: Boolean = false) =
        command("load") { put("playlistId", playlistId); put("index", index); targetHere(here) }

    suspend fun loadSongs(
        songIds: List<String>,
        index: Int = 0,
        name: String? = null,
        here: Boolean = false,
        positionMs: Long? = null,
        playInstanceId: String? = null,
    ): Outcome = if (songIds.isEmpty()) {
        Outcome.Failed(400, EMPTY_QUEUE).also { log("load without songs: not sent") }
    } else {
        command("load") {
            put("songIds", jsonIds(songIds))
            put("index", index)
            positionMs?.let { put("positionMs", it.coerceAtLeast(0)) }
            playInstanceId?.takeIf { it.isNotBlank() }?.let { put("playInstanceId", it) }
            name?.let { put("name", it) }
            targetHere(here)
        }
    }

    suspend fun loadArtist(artistId: String, order: String, shuffle: Boolean = false, here: Boolean = false) =
        command("load") {
            put("artistId", artistId)
            put("order", order)
            if (shuffle) put("shuffle", true)
            targetHere(here)
        }

    suspend fun loadStation(stationId: String, here: Boolean = false) =
        command("load") { put("stationId", stationId); targetHere(here) }

    suspend fun newQueue(name: String? = null) =
        command("new_queue") { name?.let { put("name", it) } }

    suspend fun switch(queueId: String, index: Int? = null, positionMs: Long? = null, here: Boolean = false) =
        command("switch") {
            put("queueId", queueId)
            index?.let { put("index", it) }
            positionMs?.let { put("positionMs", it.coerceAtLeast(0)) }
            targetHere(here)
        }

    suspend fun skipAlbum() = command("skipAlbum")
    suspend fun dislike(albumId: String? = null) = command("dislike") { albumId?.let { put("albumId", it) } }
    suspend fun shuffle(on: Boolean) = command("set_shuffle") { put("enabled", on) }
    suspend fun repeat(mode: String) = command("set_repeat") { put("mode", mode) }
    suspend fun transfer(toDeviceId: String) = command("transfer") { put("toDeviceId", toDeviceId) }

    // ---- Unified Connect v2 queue edits (`POST /api/v1/live/command`) ----

    suspend fun append(songIds: List<String>) =
        command("edit_insert") { put("at", "end"); put("songIds", jsonIds(songIds)) }

    suspend fun playNext(songIds: List<String>) =
        command("edit_insert") { put("at", "next"); put("songIds", jsonIds(songIds)) }

    suspend fun insertAfter(songIds: List<String>, afterEntryId: String?) =
        command("edit_insert") {
            if (afterEntryId != null) put("afterEntryId", afterEntryId) else put("at", "start")
            put("songIds", jsonIds(songIds))
        }

    suspend fun removeEntries(entryIds: List<String>) =
        command("edit_remove") { put("entryIds", jsonIds(entryIds)) }

    suspend fun moveEntries(entryIds: List<String>, toIndex: Int, baseItemsVersion: Long? = null) =
        command("edit_move") {
            put("entryIds", jsonIds(entryIds))
            put("toIndex", toIndex)
            baseItemsVersion?.let { put("baseItemsVersion", it) }
        }

    /** `POST /api/v1/live/save-as-playlist {name}`: the new playlist's id, or null. */
    suspend fun saveAsPlaylist(name: String): String? = try {
        val body = buildJsonObject { put("name", name) }.toString()
        val answer = transport.post(body, "live", "save-as-playlist", once = true)
        log("save-as-playlist -> ${answer.status}")
        if (answer.status in 200..299) json.parseToJsonElement(answer.body).jsonObject["id"]?.jsonPrimitive?.contentOrNull else null
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    /** Recent sent command labels (for diagnostics/tests). */
    val recent: List<String> get() = synchronized(sent) { sent.toList() }
    private val sent = ArrayDeque<String>()

    private suspend fun command(action: String, fields: JsonObjectBuilder.() -> Unit = {}): Outcome {
        synchronized(sent) { sent.addLast(action); if (sent.size > RECENT) sent.removeFirst() }
        val bodyJson = buildJsonObject { put("action", action); fields() }.toString()
        val once = action in ONCE
        val outcome = if (dispatch != null) {
            dispatch.invoke(action, bodyJson, once)
        } else {
            try {
                map(transport.post(bodyJson, "live", "command", once = once))
            } catch (e: CancellationException) { throw e } catch (_: Exception) { Outcome.Failed(0, null) }
        }
        log("$action -> ${describe(outcome)}")
        return outcome
    }

    private fun describe(o: Outcome): String = when (o) {
        is Outcome.Applied -> "applied${o.queue?.let { " queue=${it.id}" } ?: ""}"
        is Outcome.Failed -> "failed ${o.status} ${o.code ?: ""}".trim()
    }

    private fun JsonObjectBuilder.targetHere(here: Boolean) {
        if (here) put("targetHere", true)
    }

    companion object {
        private const val RECENT = 32
        private val ONCE = setOf("next", "previous", "new_queue", "skipAlbum", "edit_insert")
        const val EMPTY_QUEUE = "empty_queue"
        internal val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false; isLenient = true }

        /** Maps a Connect v2 `POST /api/v1/live/command` HTTP answer to an [Outcome]. */
        fun map(answer: SegnoClient.ConnectAnswer): Outcome {
            val obj = try { json.parseToJsonElement(answer.body) as? JsonObject } catch (_: Exception) { null }
            if (answer.status in 200..299) {
                val liveObj = (obj?.get("live") as? JsonObject) ?: obj?.takeIf { it.containsKey("liveRevision") }
                val live = liveObj?.let { decode(LiveSnapshot.serializer(), it) }
                    ?.let { snap -> snap.copy(queue = snap.queue?.hydrate()) }
                val queue = live?.queue ?: (obj?.get("queue") as? JsonObject)?.let { decode(SegnoQueue.serializer(), it)?.hydrate() }
                return Outcome.Applied(live, queue)
            }
            return Outcome.Failed(answer.status, obj?.str("code"))
        }

        private fun <T> decode(strategy: kotlinx.serialization.DeserializationStrategy<T>, e: JsonObject): T? =
            try { json.decodeFromJsonElement(strategy, e) } catch (_: Exception) { null }
    }
}
