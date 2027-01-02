package io.github.segno_app.core.testing

import java.io.IOException
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * Segno's queues as the contract describes them (`api-v1.md` §7.1 to
 * §7.7, §10.1 DJ queues), for the queue link tests. Ported in spirit from the Mac's `FakeSegnoQueues.swift` (81336fe).
 *
 * - §7 with versions (§7.3), `If-Match` (`428` without, `409 version_conflict` with `current`), ETags (`"<version>"` on a
 *   queue, a body hash on `GET /queues`), `304` to `If-None-Match`, `fields=runs`, `include=songs` (missing songs left out),
 *   `Idempotency-Key` replays, `playedAt`/`playedBy` (`queues: 3`), `GET /queues` last played first (DJ queues
 *   left out), one DJ queue per station (`autodj: 5`), `Segno-Server-Time` on every answer.
 * - Leases (§7.5) on a test clock ([nowMs]): `ttlMs` wishes clamped to [`leaseTtlMs`, `maxTtlMs`] (ignored below
 *   `queues: 3`), holder writes renew (never shorten without a wish), expiry freezes the live position and keeps
 *   `updatedBy`, one lease per device (`switched`), take-over `clean` when the holder answers take-over requests (a
 *   scripted [Device] with [Device.answersTakeover]) else `timeout` (a phone has no push connection). The `POST` does not
 *   block. Retention (§7.8) is left out.
 * - A scripted second device ([device]) acts through the same rules, recorded with its own id.
 * - Every request is recorded ([requests]); [level] null = `queues` not listed: every queue path answers `404`, except
 *   what a Segno Connect holder needs (`GET /queues/{id}`, `PATCH …/playback`; §7.9.1 has no feature flag).
 * - Segno Connect (§7.9) as far as the app uses it: `GET /live`, `POST /live/command` (`play`, `pause`, `jump`, `load`,
 *   `new`, `switch`, `skipAlbum`, `dislike`), `POST /live/edit` (`append`, `playNext`, `insert`, `remove`, `move`), the
 *   station rules (refill, prune) and the events the live queue sends ([push]: `live.updated`, `queue.command`).
 *   Simplified, see [command].
 *
 * Reached over HTTP through [FakeSegnoServer] (`segnoQueues`) or in-process through [client], whose calls answer on
 * the calling thread (virtual-time tests). Synthetic data only.
 */
class FakeSegnoQueues(@Volatile var nowMs: () -> Long = System::currentTimeMillis) {
    /** §3.6 `features.queues` (with `leases: 1`); null: neither listed. */
    @Volatile var level: Int? = 3
    @Volatile var leaseTtlMs = 70_000L
    @Volatile var renewMs = 30_000L
    @Volatile var takeoverTimeoutMs = 3_000L
    @Volatile var maxTtlMs = 1_200_000L
    /** In-process clients only: no answer at all (an `IOException`); the attempt is counted in [unanswered]. */
    @Volatile var offline = false
    val unanswered = CopyOnWriteArrayList<String>()
    /** Runs after each recorded request (a test can make another device act "between" two of the phone's requests). */
    @Volatile var afterRequest: (Request) -> Unit = {}

    data class Song(val id: String, val title: String, val albumId: String?, val albumName: String?, val durationMs: Long = 240_000)
    val songs = ConcurrentHashMap<String, Song>()
    /** Songs Segno no longer has (or hides): kept in `items`, left out of `include=songs` (§7.2). */
    val missing: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun addAlbum(albumId: String, name: String, vararg songIds: String, durationMs: Long = 240_000) {
        songIds.forEach { songs[it] = Song(it, it.uppercase(), albumId, name, durationMs) }
    }

    /** One request as the fake saw it; [query] the raw query, [status] its answer. */
    data class Request(val deviceId: String, val method: String, val path: String, val query: String?,
        val headers: Map<String, String>, val body: String, val status: Int) {
        override fun toString() = "$deviceId $method $path${query?.let { "?$it" } ?: ""} -> $status $body"
    }
    val requests = CopyOnWriteArrayList<Request>()
    fun requestsOf(deviceId: String): List<Request> = requests.filter { it.deviceId == deviceId }

    /** A queue's server state (a copy; see [queue]). */
    data class QueueState(
        val id: String, val name: String, val items: List<String>, val currentIndex: Int, val positionMs: Long,
        val positionAt: Long, val state: String, val finished: Boolean, val version: Long, val updatedAt: Long,
        val updatedBy: String, val playedAt: Long?, val playedBy: String?, val leaseId: String?, val leaseDevice: String?,
        val leaseExpiresAt: Long?, val station: String?, val createdBy: String,
    )

    private class Q(val id: String, var name: String, initialItems: List<String>, var currentIndex: Int, var positionMs: Long,
        var positionAt: Long, var state: String = "paused", var finished: Boolean = false, var version: Long = 1,
        var updatedAt: Long, var updatedBy: String, var playedAt: Long? = null, var playedBy: String? = null,
        var leaseId: String? = null, var leaseDevice: String? = null, var leaseGrantedAt: Long = 0, var leaseExpiresAt: Long = 0,
        var station: String? = null, val createdAt: Long, val createdBy: String) {
        var itemsVersion: Long = 1
        var playInstanceId: String = "pi_${id}_0"
        private var entrySerial = 0
        fun newEntryId() = "e_${id}_${++entrySerial}"
        var entryIds: List<String> = initialItems.map { newEntryId() }
        var items: List<String> = initialItems
            set(value) {
                if (field != value) itemsVersion++
                val available = field.zip(entryIds).toMutableList()
                entryIds = value.map { song ->
                    val i = available.indexOfFirst { it.first == song }
                    if (i < 0) newEntryId() else available.removeAt(i).second
                }
                field = value
            }
        fun snapshot() = QueueState(id, name, items, currentIndex, positionMs, positionAt, state, finished, version, updatedAt,
            updatedBy, playedAt, playedBy, leaseId, leaseDevice, leaseId?.let { leaseExpiresAt }, station, createdBy)
    }

    private val lock = Any()
    private val queues = LinkedHashMap<String, Q>()
    private val names = ConcurrentHashMap<String, String>()
    private val keys = HashMap<String, Pair<String, Answer>>()
    private val takeoverAnswerers = ConcurrentHashMap.newKeySet<String>()
    private var nextId = 0

    fun queue(id: String): QueueState? = synchronized(lock) { expireAll(); queues[id]?.snapshot() }
    val allQueues: List<QueueState> get() = synchronized(lock) { expireAll(); queues.values.map { it.snapshot() } }

    fun reset() = synchronized(lock) {
        level = 3; leaseTtlMs = 70_000; renewMs = 30_000; takeoverTimeoutMs = 3_000; maxTtlMs = 1_200_000; offline = false
        unanswered.clear(); requests.clear(); queues.clear(); keys.clear(); missing.clear(); afterRequest = {}
        liveId = null; lastPlayer = null; lastPlayerState = null; lastPlayerSince = 0; shown = null; outbox.clear(); sockets.clear()
    }

    /** §3.6 `features` members and the `leases` block for `GET /server` (empty when [level] is null). */
    fun serverFeatures(): String = level?.let { ""","queues":$it,"leases":1""" } ?: ""
    fun serverBlocks(): String = if (level == null) "" else
        ""","leases":{"ttlMs":$leaseTtlMs,"renewMs":$renewMs,"takeoverTimeoutMs":$takeoverTimeoutMs""" +
            (if ((level ?: 0) >= 3) ""","maxTtlMs":$maxTtlMs""" else "") + "}"

    data class Answer(val status: Int, val body: String = "", val etag: String? = null)

    /** Handles one queue request ([path] relative to `/api/v1/`, no query) for [deviceId]; recorded. */
    fun handle(deviceId: String, deviceName: String, method: String, path: String, query: Map<String, String>,
        headers: Map<String, String>, body: String): Answer {
        names[deviceId] = deviceName
        // The events go out under the lock, in the order the requests changed the state (a socket never gets
        // an older live view after a newer one).
        val answer = synchronized(lock) { expireAll(); route(deviceId, method, path, query, headers, body).also { publish(); flush() } }
        val request = Request(deviceId, method, path, query.entries.joinToString("&") { "${it.key}=${it.value}" }.ifEmpty { null },
            headers, body, answer.status)
        requests += request
        afterRequest(request)
        return answer
    }

    private fun route(device: String, method: String, path: String, query: Map<String, String>, headers: Map<String, String>,
        body: String): Answer {
        val fields = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
        if (path == "live" || path.startsWith("live/")) return liveRoute(device, method, path, fields)
        val parts = path.split('/')
        // §7.9.1: a Connect holder reads its queue and writes playback whether or not `queues` is listed.
        val holderPath = parts[0] == "queues" && ((parts.size == 2 && method == "GET") || (parts.size == 3 && parts[2] == "playback"))
        val level = level ?: if (holderPath) 0 else return problem(404, "not_found")
        val runs = level >= 2 && (query["include"].orEmpty().split(',').contains("runs") || query["fields"].orEmpty().split(',').contains("runs"))
        if (parts[0] != "queues") return problem(404, "not_found")
        if (parts.size == 1) return when (method) {
            "GET" -> when (query["station"]) {
                null -> list(device, runs, headers, stations = false)
                "all" -> list(device, runs, headers, stations = true)
                else -> problem(400, "invalid_request")
            }
            "POST" -> create(device, headers["Idempotency-Key"], body, fields)
            else -> problem(404, "not_found")
        }
        val q = queues[parts[1]] ?: return problem(404, "not_found")
        if (parts.size == 2) return when (method) {
            "GET" -> {
                val songs = query["include"] == "songs"
                if (!songs && !runs && headers["If-None-Match"] == "\"${q.version}\"") Answer(304, etag = "\"${q.version}\"")
                // Segno Connect: queue objects carry the §7.9.3 fields (`positionMsAt`, `albumIds`, `now`; api-v1 §7 note).
                else Answer(200, json(q, device, runs = runs, songs = songs, live = true), "\"${q.version}\"")
            }
            "PUT" -> conditional(q, headers) {
                val items = fields?.ids("items") ?: return problem(400, "invalid_request")
                val index = fields.long("currentIndex")?.toInt() ?: return problem(400, "invalid_request")
                val position = fields.long("positionMs") ?: return problem(400, "invalid_request")
                val station = fields.text("station")
                if (station != null && station.isNotEmpty() && q.station != station && queues.values.any { it.station == station })
                    return problem(400, "invalid_request")
                if (items != q.items) q.finished = false
                q.items = items; q.currentIndex = index.coerceIn(0, (items.size - 1).coerceAtLeast(0))
                q.positionMs = position.coerceAtLeast(0); q.positionAt = now()
                fields.text("name")?.let { q.name = it }
                if (station != null) q.station = station.ifEmpty { null }
                step(q, device); ok(q, device)
            }
            "PATCH" -> conditional(q, headers) {
                val name = fields?.text("name"); val station = fields?.text("station")
                if (name == null && station == null) return problem(400, "invalid_request")
                name?.let { q.name = it }
                if (station != null) {
                    if (station.isNotEmpty() && q.station != station && queues.values.any { it.station == station }) return problem(400, "invalid_request")
                    q.station = station.ifEmpty { null }
                }
                step(q, device); ok(q, device)
            }
            "DELETE" -> conditional(q, headers) {
                if (q.leaseId != null && q.leaseDevice != device && query["force"] != "true") return problem(409, "lease_held", lease = leaseJson(q, device))
                queues.remove(q.id); Answer(204)
            }
            else -> problem(404, "not_found")
        }
        return when ("${parts[2]} $method") {
            "lease POST" -> acquire(q, device, fields)
            "lease PUT" -> {
                if (q.leaseId == null || headers["Segno-Lease"] != q.leaseId) problem(409, "lease_lost", lease = leaseJson(q, device))
                else { renew(q, null); Answer(200, """{"lease":${leaseJson(q, device)}}""") }
            }
            "lease DELETE" -> {
                if (q.leaseId != null && headers["Segno-Lease"] == q.leaseId) { freeze(q); q.leaseId = null; q.leaseDevice = null; q.version++ }
                Answer(204)
            }
            "playback PATCH" -> playback(q, device, headers, fields ?: return problem(400, "invalid_request"))
            else -> problem(404, "not_found")
        }
    }

    /** §7.2: all queues, including DJ queues. */
    private fun list(device: String, runs: Boolean, headers: Map<String, String>, stations: Boolean): Answer {
        val ordered = queues.values.sortedWith(
            if ((level ?: 0) >= 3) compareByDescending<Q> { it.playedAt != null }.thenByDescending { it.playedAt ?: it.updatedAt }
                .thenByDescending { it.updatedAt }
            else compareByDescending { it.updatedAt })
        val body = """{"items":[${ordered.joinToString(",") { json(it, device, items = false, runs = runs) }}]}"""
        val etag = "\"" + java.security.MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).take(8)
            .joinToString("") { "%02x".format(it) } + "\""
        if (headers["If-None-Match"] == etag) return Answer(304, etag = etag)
        return Answer(200, body, etag)
    }

    private fun create(device: String, key: String?, body: String, fields: JsonObject?): Answer {
        if (key != null) keys[key]?.let { (sent, answer) -> return if (sent == body) answer else problem(400, "invalid_request") }
        val name = fields?.text("name")?.takeIf { it.isNotBlank() } ?: return problem(400, "invalid_request")
        val items = fields.ids("items") ?: return problem(400, "invalid_request")
        val index = (fields.long("currentIndex") ?: 0).toInt().coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val position = (fields.long("positionMs") ?: 0).coerceAtLeast(0)
        val station = fields.text("station")?.ifEmpty { null }
        val q = Q("q_${++nextId}", name, items, index, position, now(), updatedAt = now(), updatedBy = device, station = station,
            createdAt = now(), createdBy = device)
        queues[q.id] = q
        val answer = Answer(201, json(q, device), "\"1\"")
        if (key != null) keys[key] = body to answer
        return answer
    }

    private inline fun conditional(q: Q, headers: Map<String, String>, write: () -> Answer): Answer {
        val match = headers["If-Match"] ?: return problem(428, "precondition_required")
        if (match != "\"${q.version}\"") return problem(409, "version_conflict", current = json(q, null))
        return write()
    }

    private fun acquire(q: Q, device: String, fields: JsonObject?): Answer {
        val takeover = fields?.get("takeover")?.let { (it as? JsonPrimitive)?.booleanOrNull } ?: false
        val playback = fields?.get("playback") as? JsonObject
        val wish = fields?.long("ttlMs")
        var handover = "free"
        if (q.leaseId != null && q.leaseDevice != device) {
            if (!takeover) return problem(409, "lease_held", lease = leaseJson(q, device))
            val holder = q.leaseDevice!!
            freeze(q)
            if (holder in takeoverAnswerers) {
                // The holder pauses and releases at its position (§7.5 step 2): its own state write.
                val holderLease = q.leaseId!!
                q.state = "paused"; q.leaseId = null; q.leaseDevice = null; played(q, holder); step(q, holder, byDevice = true)
                // QA-Segno: that pause is the holder's own `PATCH …/playback` (recorded as its request).
                requests += Request(holder, "PATCH", "queues/${q.id}/playback", null, mapOf("Segno-Lease" to holderLease),
                    """{"kind":"state","state":"paused","positionMs":${q.positionMs},"release":true}""", 200)
                handover = "clean"
            } else {
                // QA-Segno: a holder without push is revoked at once (the `POST` answers in ms) and the
                // revoke and the grant are one version step together.
                q.state = "paused"; q.leaseId = null; q.leaseDevice = null
                handover = "timeout"
            }
        }
        if (playback != null) {
            val index = playback.long("currentIndex")?.toInt()
            val song = playback.text("songId")
            if (index != null && song != null && q.items.getOrNull(index) != song) return problem(409, "index_mismatch", current = json(q, null))
        }
        val own = q.leaseId != null && q.leaseDevice == device
        if (!own) {
            // One lease per device: acquiring here releases the device's lease elsewhere (`switched`).
            queues.values.filter { it !== q && it.leaseDevice == device }.forEach { other ->
                freeze(other); other.state = "paused"; other.leaseId = null; other.leaseDevice = null; other.version++
            }
            freeze(q)
            q.leaseId = "ls_${++nextId}"; q.leaseDevice = device; q.leaseGrantedAt = now(); q.leaseExpiresAt = now() + leaseTtlMs
        }
        renew(q, wish, exact = wish != null)
        if (playback != null) {
            playback.long("currentIndex")?.toInt()?.let { q.currentIndex = it }
            playback.long("positionMs")?.let { q.positionMs = clamp(q, it); q.positionAt = now() }
            playback.text("state")?.let { q.state = it; if (it == "playing") { q.finished = false; played(q, device) } }
            step(q, device, byDevice = true)
        } else if (!own) q.version++ // a grant steps the version; the holder's own renewal does not (§7.3)
        return Answer(200, """{"lease":${leaseJson(q, device)},"queue":${json(q, device)},"handover":"$handover"}""")
    }

    private fun playback(q: Q, device: String, headers: Map<String, String>, fields: JsonObject): Answer {
        val lease = headers["Segno-Lease"]
        val holder = lease != null
        if (holder) {
            if (q.leaseId == null || lease != q.leaseId) return problem(409, "lease_lost", lease = leaseJson(q, device))
            // §7.6: `If-Match` is optional for the holder; with it, a write based on an older version is a conflict.
            headers["If-Match"]?.let { if (it != "\"${q.version}\"") return problem(409, "version_conflict", current = json(q, null, live = true)) }
        } else {
            val match = headers["If-Match"] ?: return problem(428, "precondition_required")
            if (q.leaseId != null) return problem(409, "lease_held", lease = leaseJson(q, device))
            if (match != "\"${q.version}\"") return problem(409, "version_conflict", current = json(q, null))
        }
        val kind = fields.text("kind") ?: return problem(400, "invalid_request")
        // §7.6 (BP-CONN-36): a track write says why the item changed.
        if (kind == "track" && fields.text("cause") !in TRACK_CAUSES) return problem(400, "invalid_request")
        val index = fields.long("currentIndex")?.toInt()
        val song = fields.text("songId")
        if (index != null && song != null && q.items.getOrNull(index) != song) return problem(409, "index_mismatch", current = json(q, null))
        val state = fields.text("state")
        if (state == "playing" && !holder) return problem(409, "lease_held", lease = leaseJson(q, device))
        when (kind) {
            "heartbeat" -> {
                if (!holder) return problem(428, "precondition_required")
                fields.long("positionMs")?.let { q.positionMs = clamp(q, it) }; q.positionAt = now()
                renew(q, null)
                return ok(q, device)
            }
            "seek", "track", "state" -> {
                index?.let { q.currentIndex = it }
                val position = fields.long("positionMs")
                if (position != null) { q.positionMs = clamp(q, position); q.positionAt = now() }
                else if (kind == "track") { q.positionMs = 0; q.positionAt = now() }
                else { freeze(q) }
                if (state != null) q.state = state
                // §7.7: a track write or a start plays the queue again; only `stopped` with `finished` ends it.
                if (kind == "track" || state == "playing") q.finished = false
                if (fields.bool("finished") == true && state == "stopped") q.finished = true
                if (holder) {
                    val wish = if (kind == "track") fields.long("ttlMs") else null
                    renew(q, wish, exact = wish != null)
                    played(q, device)
                    // §7.9.4 (BP-LEASE-03): a paused write ends the lease as `release` does; the answer has `lease: null`.
                    if (fields.bool("release") == true || state == "paused") { q.leaseId = null; q.leaseDevice = null }
                }
                // Before the step, so its live.updated shows the paused last player as the play target.
                if (holder && q === live()) lastPlayed(device, state)
                step(q, device, byDevice = true)
                val answer = ok(q, device)
                // §7.9.5: a holder's move inside the station queue runs the station rules (after this write's answer).
                if (holder && (kind == "track" || index != null)) stationRules(q, device)
                return answer
            }
            else -> return problem(400, "invalid_request")
        }
    }

    // ---- lease clock ----

    private fun now() = nowMs()
    private fun duration(q: Q): Long = q.items.getOrNull(q.currentIndex)?.let { info(it)?.durationMs } ?: Long.MAX_VALUE
    private fun clamp(q: Q, position: Long) = position.coerceIn(0, duration(q))
    /** While playing: `positionMs + (now - positionAt)`, capped at the song's duration (§7.1 live position). */
    private fun livePosition(q: Q): Long =
        if (q.state == "playing") (q.positionMs + (now() - q.positionAt)).coerceIn(0, duration(q)) else q.positionMs
    private fun freeze(q: Q) { q.positionMs = livePosition(q); q.positionAt = now() }

    /** A wish sets exactly `now + clamp(wish)` (`queues: 3`); without one the lease renews to `now + ttl`, never shorter. */
    private fun renew(q: Q, wish: Long?, exact: Boolean = false) {
        if (q.leaseId == null) return
        val until = now() + if (wish != null && (level ?: 0) >= 3) wish.coerceIn(leaseTtlMs, maxOf(leaseTtlMs, maxTtlMs)) else leaseTtlMs
        q.leaseExpiresAt = if (exact && (level ?: 0) >= 3) until else maxOf(q.leaseExpiresAt, until)
    }

    /** §7.5 expiry: paused, position frozen, lease cleared, version +1, `updatedBy` unchanged. */
    private fun expireAll() {
        queues.values.filter { it.leaseId != null && now() >= it.leaseExpiresAt }.forEach { q ->
            if (q.leaseDevice == lastPlayer && q.state == "playing") { lastPlayerState = "dropped"; lastPlayerSince = now() }
            q.positionMs = if (q.state == "playing") (q.positionMs + (q.leaseExpiresAt - q.positionAt)).coerceIn(0, duration(q)) else q.positionMs
            q.positionAt = now(); q.state = "paused"; q.leaseId = null; q.leaseDevice = null; q.version++
        }
    }

    private fun played(q: Q, device: String) { if ((level ?: 0) >= 3) { q.playedAt = now(); q.playedBy = device } }
    private fun step(q: Q, device: String, byDevice: Boolean = true) {
        q.version++
        if (byDevice) { q.updatedAt = now(); q.updatedBy = device }
    }

    // ---- JSON ----

    private fun ok(q: Q, device: String) = Answer(200, json(q, device), "\"${q.version}\"")

    private fun ref(device: String?) = device?.let { """{"deviceId":${str(it)},"deviceName":${str(names[it] ?: it)}}""" } ?: "null"
    private fun leaseJson(q: Q, caller: String?): String = if (q.leaseId == null) "null" else
        """{"leaseId":${if (caller == q.leaseDevice) str(q.leaseId!!) else "null"},"deviceId":${str(q.leaseDevice!!)},""" +
            """"deviceName":${str(names[q.leaseDevice!!] ?: q.leaseDevice!!)},"grantedAt":"${time(q.leaseGrantedAt)}","expiresAt":"${time(q.leaseExpiresAt)}",""" +
            """"renewMs":$renewMs}"""

    /** [live]: the Connect members too (§7.9.2 `positionMsAt`, §7.9.3 `now`, §2.15 `albumIds`). */
    private fun json(q: Q, caller: String?, items: Boolean = true, runs: Boolean = false, songs: Boolean = false, live: Boolean = false): String {
        val b = StringBuilder("{")
        b.append(""""id":"${q.id}","name":${str(q.name)},"itemsVersion":${q.itemsVersion},"repeat":"off",""")
        if (items) {
            b.append(""""items":[${q.items.joinToString(",") { str(it) }}],""")
            val entriesJson = q.items.mapIndexed { i, songId ->
                val albumId = albumOf(songId)?.let(::str) ?: "null"
                val dur = info(songId)?.durationMs ?: 240_000L
                """{"entryId":"${q.entryIds[i]}","songId":${str(songId)},"albumId":$albumId,"durationMs":$dur}"""
            }.joinToString(",")
            b.append(""""entries":[$entriesJson],""")
        }
        val curSong = q.items.getOrNull(q.currentIndex)
        val playbackJson = curSong?.let { songId ->
            """{"entryId":"${q.entryIds[q.currentIndex]}","songId":${str(songId)},"index":${q.currentIndex},"positionMs":${livePosition(q)},"playInstanceId":${str(q.playInstanceId)}}"""
        } ?: "null"
        b.append(""""playback":$playbackJson,""")
        b.append(""""itemCount":${q.items.size},"currentIndex":${q.currentIndex},"currentSongId":${curSong?.let(::str) ?: "null"},""")
        b.append(""""positionMs":${q.positionMs},"positionAt":"${time(q.positionAt)}","state":"${q.state}","finished":${q.finished},""")
        b.append(""""version":${q.version},"updatedAt":"${time(q.updatedAt)}","updatedBy":${ref(q.updatedBy)},""")
        if ((level ?: 0) >= 3) b.append(""""playedAt":${q.playedAt?.let { "\"${time(it)}\"" } ?: "null"},"playedBy":${ref(q.playedBy)},""")
        b.append(""""lease":${leaseJson(q, caller)},"createdAt":"${time(q.createdAt)}","createdBy":${ref(q.createdBy)}""")
        q.station?.let { b.append(""","station":${str(it)}""") }
        if (runs) b.append(""","runs":${runsJson(q.items)}""")
        if (songs) b.append(""","songs":{${q.items.distinct().filter { it !in missing }.mapNotNull { songEntry(it) }.joinToString(",")}}""")
        if (live) {
            b.append(""","positionMsAt":${livePosition(q)},"albumIds":[${q.items.joinToString(",") { albumOf(it)?.let(::str) ?: "null" }}]""")
            val now = q.items.getOrNull(q.currentIndex)?.takeIf { it !in missing }?.let { id -> info(id)?.let { id to it } }
            b.append(""","now":""").append(now?.let { (id, s) ->
                """{"songId":${str(id)},"title":${str(s.title)},"artistName":"Synthetic Artist","albumId":${s.albumId?.let(::str) ?: "null"},""" +
                    """"albumName":${s.albumName?.let(::str) ?: "null"},"cover":${s.albumId?.let { """{"id":${str("cv_$it")}}""" } ?: "null"},"durationMs":${s.durationMs}}"""
            } ?: "null")
        }
        return b.append("}").toString()
    }

    /**
     * One `include=songs` entry: the Segno half's §4.5 Song ([songJson]) with this fake's own [songs] fields on top (a
     * test's title, album and length win); only [songs]: the short form; neither: left out (a missing song).
     */
    private fun songEntry(id: String): String? {
        val own = songs[id]
        val row = songJson(id)?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
        if (row == null) return own?.let { s ->
            """${str(s.id)}:{"id":${str(s.id)},"title":${str(s.title)},"albumId":${s.albumId?.let(::str) ?: "null"},""" +
                """"albumName":${s.albumName?.let(::str) ?: "null"},"artistName":"Synthetic Artist","albumArtistName":"Synthetic Artist","durationMs":${s.durationMs}}"""
        }
        if (own == null) return "${str(id)}:$row"
        val merged = row.toMutableMap()
        merged["title"] = JsonPrimitive(own.title); merged["albumName"] = own.albumName?.let(::JsonPrimitive) ?: JsonNull
        merged["durationMs"] = JsonPrimitive(own.durationMs)
        if (own.albumId != row.text("albumId")) {
            merged["albumId"] = own.albumId?.let(::JsonPrimitive) ?: JsonNull
            merged["cover"] = own.albumId?.let { JsonObject(mapOf("id" to JsonPrimitive("cv_$it"))) } ?: JsonNull
        }
        return "${str(id)}:${JsonObject(merged)}"
    }

    /** A song's title, album and length: this fake's own [songs], else the Segno half's row; null: unknown. */
    private fun info(id: String): Song? = songs[id] ?: songJson(id)?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
        ?.let { o -> Song(id, o.text("title") ?: id, o.text("albumId"), o.text("albumName"), o.long("durationMs") ?: 240_000) }

    private fun runsJson(items: List<String>): String {
        val out = mutableListOf<String>()
        var start = 0
        while (start < items.size) {
            val key = albumOf(items[start])
            var end = start
            while (end + 1 < items.size && albumOf(items[end + 1]) == key) end++
            val count = end - start + 1
            out += if (key == null) """{"albumId":null,"start":$start,"count":$count}""" else {
                val s = info(items[start])!!
                """{"albumId":${str(key)},"albumName":${str(s.albumName.orEmpty())},"artistName":"Synthetic Artist","cover":{"id":${str("cv_$key")}},""" +
                    """"start":$start,"count":$count${if (count == 1) ""","title":${str(s.title)}""" else ""}}"""
            }
            start = end + 1
        }
        return "[${out.joinToString(",")}]"
    }
    private fun albumOf(id: String) = if (id in missing) null else info(id)?.albumId

    // ---- Segno Connect (§7.9): the live queue, its commands and edits, the live view and its events ----

    /** A station pick (§10.1): the album and its song ids, or the problem [code] (`not_found`, `nothing_to_play`). */
    data class Pick(val albumId: String?, val songIds: List<String>, val code: String? = null, val stationName: String? = null)

    /** The Segno half's §4.5 Song object by id (null: unknown or hidden); [FakeSegnoApi] sets it. */
    @Volatile var songJson: (String) -> String? = { null }
    /** `load {albumId}` / `load {playlistId}`: the visible song ids in order; null: unknown. */
    @Volatile var albumSongs: (String) -> List<String>? = { null }
    @Volatile var playlistSongs: (String) -> List<String>? = { null }
    /** §10.1 the pick Segno makes itself (station start, refill, Skip album, Dislike). */
    @Volatile var stationPick: (station: String, exclude: List<String>, skipped: String?) -> Pick = { _, _, _ -> Pick(null, emptyList(), "not_found") }
    /** `dislike`: Segno takes the album off the station for good. */
    @Volatile var disliked: (station: String, albumId: String) -> Unit = { _, _ -> }
    /** One events frame for [deviceId]'s sockets (every socket when null); [FakeSegnoApi] sets it. Called under the lock. */
    @Volatile var push: (deviceId: String?, type: String, data: String) -> Unit = { _, _, _ -> }

    private var liveId: String? = null
    private var liveRevision = 1L
    private var lastPlayer: String? = null
    private var lastPlayerState: String? = null
    private var lastPlayerSince = 0L
    /** Open events sockets per device (`online`, §7.9.3). */
    private val sockets = HashMap<String, Int>()
    private val outbox = mutableListOf<Triple<String?, String, String>>()
    /** What the last `live.updated` showed (heartbeats and renewals send none). */
    private var shown: String? = null

    /**
     * An events socket of [deviceId] opened. Under the lock, so no other event comes between: [register]
     * gets the live view, adds the socket and sends `hello` and that view; then the others see the device online.
     */
    fun opened(deviceId: String, deviceName: String, register: (view: String) -> Unit) = synchronized(lock) {
        names[deviceId] = deviceName; expireAll()
        register(liveEventData())
        sockets.merge(deviceId, 1, Int::plus); publish(); flush()
    }

    fun closed(deviceId: String) = synchronized(lock) {
        sockets.computeIfPresent(deviceId) { _, n -> (n - 1).takeIf { it > 0 } }; publish(); flush()
    }

    /** §7.9.4 the live queue: the held one (the one made live first), else the one Segno made live last, else the latest written. */
    private fun live(): Q? {
        val made = liveId?.let { queues[it] }
        if (made?.leaseId != null) return made
        return queues.values.firstOrNull { it.leaseId != null } ?: made ?: queues.values.maxByOrNull { it.updatedAt }
    }

    /** After every request: a `live.updated` to every socket when the live view changed. */
    private fun publish() {
        val q = live()
        val seen = "${q?.id}|${q?.version}|${q?.leaseDevice}|${q?.state}|$lastPlayer|$lastPlayerState|${sockets.keys.sorted()}"
        if (seen == shown) return
        shown = seen
        liveRevision++
        outbox += Triple(null, "live.updated", liveEventData())
    }

    private fun liveEventData(): String =
        """{"liveRevision":$liveRevision,"serverTime":"${time(now())}","live":${liveView(null)}}"""

    /** Sends the queued events; only under [lock], so they go out in the order the state changed. */
    private fun flush() { val frames = outbox.toList(); outbox.clear(); frames.forEach { (to, type, data) -> push(to, type, data) } }

    /** Connect v2 live snapshot (`liveRevision`, `serverTime`, `activePlayer`, `queue`, `devices`, `lastPlayer`). */
    private fun liveView(caller: String?): String {
        val q = live()
        val devices = names.keys.sortedByDescending { it in sockets }.joinToString(",") { d ->
            """{"deviceId":${str(d)},"deviceName":${str(names[d] ?: d)},"platform":"test","app":"segno-test","kind":"phone",""" +
                """"online":${d in sockets},"isHolder":${q?.leaseDevice == d},"canPlay":true,"lastSeenAt":"${time(now())}"}"""
        }
        val activePlayer = q?.takeIf { it.leaseDevice != null && it.state == "playing" }?.let { active ->
            val d = active.leaseDevice!!
            """{"deviceId":${str(d)},"deviceName":${str(names[d] ?: d)},"expiresAt":"${time(active.leaseExpiresAt)}","activationKind":"play"}"""
        } ?: "null"
        val target = lastPlayer?.takeIf { it in sockets && (q?.leaseDevice == it || lastPlayerState == "paused") }
        val playTarget = target?.let { """{"deviceId":${str(it)},"deviceName":${str(names[it] ?: it)},"reason":"lastPlayer"}""" }
            ?: """{"deviceId":null,"deviceName":null,"reason":"here"}"""
        val last = lastPlayer?.takeIf { q != null && q.items.isNotEmpty() && !q.finished }?.let {
            """{"deviceId":${str(it)},"deviceName":${str(names[it] ?: it)},"platform":"test","kind":"phone","online":${it in sockets},""" +
                """"state":"$lastPlayerState","since":"${time(lastPlayerSince)}"}"""
        } ?: "null"
        return """{"liveRevision":$liveRevision,"serverTime":"${time(now())}","activePlayer":$activePlayer,""" +
            """"liveQueueId":${q?.id?.let(::str) ?: "null"},"queue":${q?.let { json(it, caller, live = true) } ?: "null"},""" +
            """"devices":[$devices],"playTarget":$playTarget,"resumeWindowEndsAt":null,"lastPlayer":$last,"endOfQueue":null,""" +
            """"nowPlayingAlbumId":${nowPlayingAlbum(q, target)?.let(::str) ?: "null"}}"""
    }

    /**
     * §7.9.3 `nowPlayingAlbumId`: the current song's album while the live queue plays, or while it waits paused for its
     * play target (here every paused last player online: no resume window is modelled). Not a whole-album run check.
     */
    private fun nowPlayingAlbum(q: Q?, target: String?): String? {
        if (q == null || q.finished || q.items.isEmpty()) return null
        val waiting = q.state == "playing" && q.leaseId != null || target != null && lastPlayerState == "paused"
        return if (waiting) q.items.getOrNull(q.currentIndex)?.let(::albumOf) else null
    }

    /** A holder's write on the live queue: who played it last and what it does now (display only, §7.9.3). */
    private fun lastPlayed(device: String, state: String?) {
        val now = when (state) { "playing" -> "playing"; "paused", "stopped" -> "paused"; else -> return }
        if (lastPlayer == device && lastPlayerState == now) return
        lastPlayer = device; lastPlayerState = now; lastPlayerSince = now()
    }

    private fun liveRoute(device: String, method: String, path: String, fields: JsonObject?): Answer {
        if (path == "live" && method == "GET") return Answer(200, liveView(device))
        if (path == "live/playback" && method == "PATCH") return livePlaybackPatch(device, fields ?: return problem(400, "invalid_request"))
        if (method != "POST" || fields == null) return problem(if (method == "POST") 400 else 404, if (method == "POST") "invalid_request" else "not_found")
        return when (path) {
            "live/command" -> command(device, fields)
            "live/edit" -> edit(device, fields)
            else -> problem(404, "not_found")
        }
    }

    /** Connect v2 `PATCH /api/v1/live/playback`: active player heartbeats, track advances, seeks, and EOQ finish. */
    private fun livePlaybackPatch(device: String, f: JsonObject): Answer {
        val q = live()
        if (q == null || q.leaseDevice != device || q.state != "playing") {
            return problem(409, "not_active")
        }
        f.long("index")?.toInt()?.takeIf { it in q.items.indices }?.let { q.currentIndex = it }
        f.long("positionMs")?.let { q.positionMs = clamp(q, it); q.positionAt = now() }
        if (f.bool("finished") == true) {
            q.finished = true; q.state = "stopped"; q.leaseId = null; q.leaseDevice = null; lastPaused(device)
        } else {
            renew(q, null)
            lastPlayed(device, "playing")
        }
        liveRevision++
        return Answer(
            200,
            """{"liveRevision":$liveRevision,"itemsVersion":${q.itemsVersion},"serverTime":"${time(now())}","expiresAt":"${time(q.leaseExpiresAt)}"}""",
        )
    }

    private fun command(device: String, f: JsonObject): Answer {
        val id = f.text("commandId") ?: "c_${++nextId}"
        val q = live()
        return when (f.text("action")) {
            "play" -> if (q == null || q.items.isEmpty()) problem(400, "empty_queue") else playHere(q, device, id)
            "pause" -> pause(q, device, id)
            "jump" -> jump(q, device, id, f)
            "load" -> load(device, id, f)
            "new", "new_queue" -> { val fresh = emptyLive(device, f.text("name").orEmpty()); liveRevision++; outcome(id, fresh, device, "applied") }
            "switch" -> switch(device, id, f)
            "transfer" -> if (q == null || q.items.isEmpty()) problem(400, "empty_queue") else playHere(q, f.text("toDeviceId") ?: device, id)
            "claim" -> {
                val targetQ = f.text("queueId")?.let(queues::get) ?: q ?: return problem(404, "not_found")
                val entryId = f.text("entryId")
                val songId = f.text("songId")
                val matchedIdx = when {
                    entryId != null -> targetQ.entryIds.indexOf(entryId).takeIf {
                        it >= 0 && (songId.isNullOrEmpty() || targetQ.items[it] == songId)
                    }
                    !songId.isNullOrEmpty() -> targetQ.items.indexOf(songId).takeIf { it >= 0 }
                    else -> f.long("index")?.toInt()?.takeIf { it in targetQ.items.indices } ?: targetQ.currentIndex
                }
                if (matchedIdx != null) {
                    targetQ.currentIndex = matchedIdx
                    f.long("positionMs")?.let { targetQ.positionMs = clamp(targetQ, it); targetQ.positionAt = now() }
                    f.text("playInstanceId")?.takeIf { it.isNotBlank() }?.let { targetQ.playInstanceId = it }
                }
                playHere(targetQ, device, id)
            }
            "skipAlbum" -> skipAlbum(q, device, id)
            "dislike" -> dislike(q, device, id, f)
            "edit_insert", "edit_remove", "edit_move" -> editV2(device, f)
            else -> problem(400, "invalid_request")
        }
    }

    private fun editV2(device: String, f: JsonObject): Answer {
        val q = live() ?: return problem(400, "invalid_request")
        if (f.long("baseItemsVersion")?.let { it != q.itemsVersion } == true)
            return problem(409, "version_conflict", current = json(q, null, live = true))
        fun mismatch() = problem(409, "index_mismatch", current = json(q, null, live = true))
        val translated = mutableMapOf<String, kotlinx.serialization.json.JsonElement>()
        when (f.text("action")) {
            "edit_insert" -> {
                val ids = f.ids("songIds") ?: f.text("songId")?.let(::listOf) ?: return problem(400, "invalid_request")
                val after = f.text("afterEntryId")
                val at = if (after != null) {
                    val index = q.entryIds.indexOf(after)
                    if (index < 0) return mismatch()
                    index + 1
                } else when (f.text("at")) {
                    null, "end" -> q.items.size
                    "start" -> 0
                    "next" -> if (q.items.isEmpty()) 0 else q.currentIndex + 1
                    else -> return problem(400, "invalid_request")
                }
                translated["op"] = JsonPrimitive("insert")
                translated["at"] = JsonPrimitive(at)
                translated["songIds"] = JsonArray(ids.map(::JsonPrimitive))
            }
            else -> {
                val ids = f.ids("entryIds") ?: f.text("entryId")?.let(::listOf) ?: return problem(400, "invalid_request")
                val indices = ids.map { q.entryIds.indexOf(it) }
                if (indices.any { it < 0 }) return mismatch()
                translated["indices"] = JsonArray(indices.map(::JsonPrimitive))
                if (f.text("action") == "edit_move") {
                    translated["op"] = JsonPrimitive("move")
                    translated["at"] = f["toIndex"] ?: return problem(400, "invalid_request")
                } else translated["op"] = JsonPrimitive("remove")
            }
        }
        return edit(device, JsonObject(translated))
    }

    /** Connect v2 command answer carrying `live` (plus v1 compatibility fields). */
    private fun outcome(commandId: String, q: Q?, caller: String, outcome: String, target: String? = null, withQueue: Boolean = true,
        status: Int = 200): Answer = Answer(status,
        """{"live":${liveView(caller)},"commandId":${str(commandId)},"queueId":${q?.id?.let(::str) ?: "null"},"outcome":"$outcome","target":${ref(target)},""" +
            """"lease":${if (outcome == "play_here" && q != null) leaseJson(q, caller) else "null"},""" +
            """"queue":${if (withQueue && q != null) json(q, caller, live = true) else "null"}}""")

    /** §7.9.8 a `queue.command` to [to]'s sockets ([args] its `args`). */
    private fun routeTo(to: String, q: Q, action: String, commandId: String, args: String = "{}") {
        outbox += Triple(to, "queue.command", """{"commandId":${str(commandId)},"queueId":${str(q.id)},"action":"$action",""" +
            """"version":${q.version},"args":$args,"lease":null,"playback":null,"from":null,"expiresAt":"${time(now() + COMMAND_TTL_MS)}"}""")
    }

    private fun onlineHolder(q: Q): String? = q.leaseDevice?.takeIf { it in sockets }

    /** Segno takes [q]'s lease away: its holder gets `stop` (§7.9.8) and the queue pauses at its place. */
    private fun stop(q: Q, reason: String) {
        val holder = q.leaseDevice ?: return
        if (holder in sockets) routeTo(holder, q, "stop", "c_${++nextId}", """{"reason":"$reason","leaseId":${str(q.leaseId!!)}}""")
        freeze(q); q.state = "paused"; q.leaseId = null; q.leaseDevice = null; q.version++
        lastPaused(holder)
    }

    /**
     * §7.9.7 play here: [q] becomes live and [device] holds it (the same lease when it holds it already, else a new one);
     * any other holder of it, and of the queue live before, gets `stop`; the device's lease elsewhere goes (one per device).
     */
    private fun playHere(q: Q, device: String, commandId: String): Answer {
        live()?.takeIf { it !== q && it.leaseDevice != null && it.leaseDevice != device }?.let { stop(it, "resumed_elsewhere") }
        if (q.leaseId != null && q.leaseDevice == device) renew(q, null) else {
            if (q.leaseDevice != null) stop(q, "resumed_elsewhere")
            queues.values.filter { it !== q && it.leaseDevice == device }.forEach { freeze(it); it.state = "paused"; it.leaseId = null; it.leaseDevice = null; it.version++ }
            freeze(q)
            q.leaseId = "ls_${++nextId}"; q.leaseDevice = device; q.leaseGrantedAt = now(); q.leaseExpiresAt = now() + leaseTtlMs
            q.version++
        }
        liveId = q.id; q.finished = false; q.state = "playing"; q.positionAt = now(); lastPlayed(device, "playing"); liveRevision++
        return outcome(commandId, q, device, "play_here", target = device)
    }

    private fun pause(q: Q?, device: String, commandId: String): Answer {
        if (q == null) return outcome(commandId, null, device, "applied")
        // Connect v2 applies pause on the server, including when the active player is online.
        if (q.state == "playing") {
            freeze(q); q.state = "paused"; q.leaseDevice?.let(::lastPaused)
            q.leaseId = null; q.leaseDevice = null; step(q, device); liveRevision++
        }
        return outcome(commandId, q, device, "applied")
    }

    /** §7.9.3: the last player that Segno stopped or paused is `paused` (display only). */
    private fun lastPaused(device: String) {
        if (lastPlayer == device && lastPlayerState == "playing") { lastPlayerState = "paused"; lastPlayerSince = now() }
    }

    private fun jump(q: Q?, device: String, commandId: String, f: JsonObject): Answer {
        if (q == null || q.items.isEmpty()) return problem(400, "empty_queue")
        val index = (f.text("entryId")?.let { q.entryIds.indexOf(it).takeIf { i -> i >= 0 } }
            ?: f.long("index")?.toInt())?.takeIf { it in q.items.indices } ?: return problem(400, "invalid_request")
        f.text("songId")?.let { if (q.items[index] != it) return problem(409, "index_mismatch", current = json(q, null, live = true)) }
        val position = (f.long("positionMs") ?: 0).coerceAtLeast(0)
        onlineHolder(q)?.let {
            routeTo(it, q, "jump", commandId, """{"index":$index,"positionMs":$position}""")
            return outcome(commandId, q, device, "sent", target = it, withQueue = false)
        }
        q.currentIndex = index; q.positionMs = clamp(q, position); q.positionAt = now(); q.finished = false; step(q, device); liveRevision++
        stationRules(q, device)
        return outcome(commandId, q, device, "applied")
    }

    /** `load`: a new queue with the list, made live, played here (a station: its DJ queue, continued, §10.1). */
    private fun load(device: String, commandId: String, f: JsonObject): Answer {
        f.text("stationId")?.let { return loadStation(device, commandId, it, f.text("name")) }
        val albumId = f.text("albumId"); val playlistId = f.text("playlistId")
        val items = when {
            albumId != null -> albumSongs(albumId) ?: return problem(404, "not_found")
            playlistId != null -> playlistSongs(playlistId) ?: return problem(404, "not_found")
            f["songIds"] is JsonArray -> f.ids("songIds").orEmpty()
            else -> return problem(400, "invalid_request")
        }
        if (items.none { it !in missing && info(it) != null }) return problem(400, "empty_queue")
        val index = (f.long("index") ?: 0).toInt().coerceIn(0, items.size - 1)
        val name = f.text("name") ?: albumId?.let { info(items[0])?.albumName } ?: "Queue"
        val q = Q("q_${++nextId}", name, items, index, (f.long("positionMs") ?: 0).coerceAtLeast(0), now(), updatedAt = now(),
            updatedBy = device, createdAt = now(), createdBy = device)
        queues[q.id] = q
        return playHere(q, device, commandId)
    }

    /**
     * §10.1 (`autodj: 5`, BP-CONN-34): if this station is already live and actively playing, keep its queue;
     * otherwise create a fresh DJ queue with two picks.
     */
    private fun loadStation(device: String, commandId: String, station: String, name: String?): Answer {
        val current = live()
        if (current != null && current.station == station && current.leaseId != null && !current.finished) {
            stationRules(current, device, notify = false)
            return playHere(current, device, commandId)
        }
        val first = stationPick(station, emptyList(), null)
        first.code?.let { return problem(404, it) }
        val title = name ?: first.stationName ?: station
        val q = Q("q_${++nextId}", title, first.songIds, 0, 0, now(), updatedAt = now(), updatedBy = device, station = station,
            createdAt = now(), createdBy = device).also { queues[it.id] = it }
        stationRules(q, device, notify = false)
        return playHere(q, device, commandId)
    }

    /** `new` (and `switch` to an empty queue): [q] (else a new empty queue) is live; its holder gets `stop new_queue`. */
    private fun emptyLive(device: String, name: String, q: Q? = null): Q {
        live()?.takeIf { it !== q }?.let { stop(it, "new_queue") }
        val fresh = q ?: Q("q_${++nextId}", name, emptyList(), 0, 0, now(), updatedAt = now(), updatedBy = device, createdAt = now(),
            createdBy = device).also { queues[it.id] = it }
        liveId = fresh.id
        return fresh
    }

    private fun switch(device: String, commandId: String, f: JsonObject): Answer {
        val q = queues[f.text("queueId") ?: return problem(400, "invalid_request")] ?: return problem(404, "not_found")
        if (q.items.isEmpty()) {
            val fresh = emptyLive(device, q.name, q)
            liveRevision++
            return outcome(commandId, fresh, device, "applied")
        }
        val index = f.long("index")?.toInt(); val position = f.long("positionMs")
        if (index != null || position != null) {
            index?.let { q.currentIndex = it.coerceIn(0, q.items.size - 1); q.positionMs = 0 }
            position?.let { q.positionMs = clamp(q, it) }
            q.positionAt = now(); step(q, device)
        }
        return playHere(q, device, commandId)
    }

    /** The first and last index of the current item's album run. */
    private fun currentRun(q: Q): IntRange {
        val albums = q.items.map(::albumOf)
        val at = q.currentIndex.coerceIn(0, albums.size - 1)
        var start = at; while (start > 0 && albums[start - 1] == albums[at]) start--
        var end = at; while (end + 1 < albums.size && albums[end + 1] == albums[at]) end++
        return start..end
    }

    /**
     * §7.9.5 the station rules on a move in the station queue: the albums before the current one go (prune), and when
     * the current item is in the last album Segno appends its next pick (`exclude` = the queue's albums). Changed items
     * go to an online holder as `items` ([notify]).
     */
    private fun stationRules(q: Q, device: String, notify: Boolean = true) {
        val station = q.station ?: return
        if (q.items.isEmpty()) return
        val before = q.items
        val run = currentRun(q)
        // `exclude` = the queue's albums as the move found them, the ones the prune removes included.
        val exclude = q.items.mapNotNull(::albumOf).distinct()
        if (run.first > 0) { q.items = q.items.drop(run.first); q.currentIndex -= run.first }
        if (run.last - run.first == q.items.size - 1) {
            val pick = stationPick(station, exclude, null)
            if (pick.code == null) q.items = q.items + pick.songIds
        }
        if (q.items == before) return
        step(q, device, byDevice = false)
        if (notify) onlineHolder(q)?.let { routeTo(it, q, "items", "c_${++nextId}") }
    }

    /** A station change Segno wrote: an online holder plays from the new place (`load`, [moved]) or reads the list (`items`). */
    private fun stationAnswer(q: Q, device: String, commandId: String, moved: Boolean): Answer {
        if (moved) return playHere(q, device, commandId)
        step(q, device)
        liveRevision++
        return outcome(commandId, q, device, "applied")
    }

    /** `skipAlbum`: the current album's run goes, the first item after it plays from 0:00, one pick with `skipped`. */
    private fun skipAlbum(q: Q?, device: String, commandId: String): Answer {
        val station = q?.station ?: return problem(400, "not_station")
        if (q.items.isEmpty()) return problem(400, "empty_queue")
        val run = currentRun(q)
        val album = albumOf(q.items[q.currentIndex])
        val exclude = q.items.mapNotNull(::albumOf).distinct()
        q.items = q.items.take(run.first) + q.items.drop(run.last + 1)
        q.currentIndex = run.first.coerceAtMost((q.items.size - 1).coerceAtLeast(0)); q.positionMs = 0; q.positionAt = now()
        val pick = stationPick(station, exclude, album)
        if (pick.code == null) q.items = q.items + pick.songIds
        return stationAnswer(q, device, commandId, moved = true)
    }

    /** `dislike`: Segno records it, every item of the album goes, the cursor moves on when it was current, one pick without `skipped`. */
    private fun dislike(q: Q?, device: String, commandId: String, f: JsonObject): Answer {
        val station = q?.station ?: return problem(400, "not_station")
        val currentAlbum = q.items.getOrNull(q.currentIndex)?.let(::albumOf)
        val album = f.text("albumId") ?: currentAlbum ?: return problem(400, "invalid_request")
        disliked(station, album)
        val exclude = q.items.mapNotNull(::albumOf).distinct()
        val wasCurrent = album == currentAlbum
        val next = if (wasCurrent) currentRun(q).last + 1 else q.currentIndex
        val index = q.items.take(next).count { albumOf(it) != album }
        q.items = q.items.filter { albumOf(it) != album }
        q.currentIndex = index.coerceAtMost((q.items.size - 1).coerceAtLeast(0))
        if (wasCurrent) { q.positionMs = 0; q.positionAt = now() }
        val pick = stationPick(station, exclude, null)
        if (pick.code == null) q.items = q.items + pick.songIds
        return stationAnswer(q, device, commandId, moved = wasCurrent)
    }

    /**
     * §7.9.6 `POST /live/edit` on the live queue: `append`, `playNext`, `insert` (`songIds`), `remove` (`indices` or
     * `from`/`count`), `move` (`from`, `at`; or the group move's `indices`, `at`, BP-CONN-24), with the `songIds`/`songId`
     * guards; the current song stays current (removed: the item now at its index, from 0:00); a DJ queue too
     * (BP-CONN-40; Segno's refill after it is not modelled). An online holder other than the caller gets `items`. Simplified: no `artistId` adds; no live
     * queue at all is `400`.
     */
    private fun edit(device: String, f: JsonObject): Answer {
        val commandId = f.text("commandId") ?: "c_${++nextId}"
        val q = live() ?: return problem(400, "invalid_request")
        val ids = f.ids("songIds")
        val list = q.items.mapIndexed { i, id -> Pair<Int?, String>(i, id) }.toMutableList()
        fun mismatch() = problem(409, "index_mismatch", current = json(q, null, live = true))
        when (f.text("op")) {
            "append", "playNext", "insert" -> {
                if (ids == null) return problem(400, "invalid_request")
                if (ids.any { info(it) == null }) return problem(422, "unknown_items")
                val at = when (f.text("op")) {
                    "append" -> list.size
                    "playNext" -> if (list.isEmpty()) 0 else q.currentIndex + 1
                    else -> f.long("at")?.toInt()?.takeIf { it in 0..list.size } ?: return problem(400, "invalid_request")
                }
                list.addAll(at, ids.map { null to it })
            }
            "remove" -> {
                val indices = (f["indices"] as? JsonArray)?.map { (it as JsonPrimitive).content.toInt() }
                    ?: f.long("from")?.toInt()?.let { from -> (from until from + (f.long("count") ?: 1).toInt()).toList() }
                    ?: return problem(400, "invalid_request")
                if (indices.any { it !in q.items.indices } || indices.toSet().size != indices.size) return problem(400, "invalid_request")
                if (ids != null && ids != indices.map { q.items[it] }) return mismatch()
                list.removeAll { it.first?.let { i -> i in indices } == true }
            }
            "move" -> {
                // §7.9.6 group move: the entries move as one block in list order, the first ending up at `at`. An empty
                // `indices` is no group (as Segno's `edit.go`): `from` decides.
                val group = (f["indices"] as? JsonArray)?.map { (it as JsonPrimitive).content.toInt() }.orEmpty()
                if (group.isNotEmpty()) {
                    if (f["from"] != null || f["songId"] != null) return problem(400, "invalid_request")
                    if (group.any { it !in q.items.indices } || group.toSet().size != group.size) return problem(400, "invalid_request")
                    if (ids != null && ids.size != group.size) return problem(400, "invalid_request")
                    val at = f.long("at")?.toInt()?.takeIf { it in 0..q.items.size - group.size } ?: return problem(400, "invalid_request")
                    if (ids != null && ids != group.map { q.items[it] }) return mismatch()
                    val block = group.sorted().map { list[it] }
                    list.removeAll { it in block }
                    list.addAll(at, block)
                } else {
                    if (ids != null) return problem(400, "invalid_request")
                    val from = f.long("from")?.toInt()?.takeIf { it in q.items.indices } ?: return problem(400, "invalid_request")
                    val at = f.long("at")?.toInt()?.takeIf { it in q.items.indices } ?: return problem(400, "invalid_request")
                    f.text("songId")?.let { if (q.items[from] != it) return mismatch() }
                    list.add(at, list.removeAt(from))
                }
            }
            else -> return problem(400, "invalid_request")
        }
        val kept = list.indexOfFirst { it.first == q.currentIndex }
        if (list.map { it.second } != q.items) q.finished = false
        val oldEntryIds = q.entryIds
        val oldItems = q.items
        q.items = list.map { it.second }
        q.entryIds = list.map { pair -> pair.first?.let { oldEntryIds[it] } ?: q.newEntryId() }
        if (q.items == oldItems && q.entryIds != oldEntryIds) q.itemsVersion++
        if (kept >= 0) q.currentIndex = kept else {
            q.currentIndex = q.currentIndex.coerceAtMost((q.items.size - 1).coerceAtLeast(0)); q.positionMs = 0; q.positionAt = now()
        }
        step(q, device)
        liveRevision++
        onlineHolder(q)?.takeIf { it != device }?.let { routeTo(it, q, "items", commandId) }
        return outcome(commandId, q, device, "applied", status = 200)
    }

    // ---- the scripted second device ----

    /** A device that plays, pauses, edits and takes over through the same rules (recorded with [id]). */
    fun device(id: String, name: String, answersTakeover: Boolean = true): Device = Device(id, name).also {
        names[id] = name; if (answersTakeover) takeoverAnswerers += id else takeoverAnswerers -= id
    }

    inner class Device internal constructor(val id: String, val name: String) {
        private val leases = ConcurrentHashMap<String, String>()
        private fun call(method: String, path: String, body: String = "", headers: Map<String, String> = emptyMap(),
            query: Map<String, String> = emptyMap()) = handle(id, name, method, path, query, headers, body)
        private fun leaseOf(answer: Answer, queueId: String) {
            if (answer.status != 200) return
            val lease = Json.parseToJsonElement(answer.body).jsonObject["lease"] as? JsonObject ?: return
            (lease["leaseId"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { leases[queueId] = it }
        }
        fun lease(queueId: String): String? = leases[queueId]

        /** `POST /queues`; the new (or reused station) queue's id. */
        fun create(name: String, items: List<String>, currentIndex: Int = 0, positionMs: Long = 0, station: String? = null): String {
            val body = """{"name":${str(name)},"items":[${items.joinToString(",") { str(it) }}],"currentIndex":$currentIndex,""" +
                """"positionMs":$positionMs${station?.let { ""","station":${str(it)}""" } ?: ""}}"""
            val answer = call("POST", "queues", body)
            check(answer.status in 200..201) { "create: $answer" }
            return (Json.parseToJsonElement(answer.body).jsonObject["id"] as JsonPrimitive).content
        }
        /** Acquire with `playback: playing` at [currentIndex]/[positionMs] (the queue's own when null). */
        fun play(queueId: String, currentIndex: Int? = null, positionMs: Long? = null, takeover: Boolean = false, ttlMs: Long? = null): Answer {
            val q = queue(queueId)!!
            val index = currentIndex ?: q.currentIndex
            val body = """{"takeover":$takeover,"playback":{"currentIndex":$index,"songId":${str(q.items[index])},""" +
                """"positionMs":${positionMs ?: q.positionMs},"state":"playing"}${ttlMs?.let { ""","ttlMs":$it""" } ?: ""}}"""
            return call("POST", "queues/$queueId/lease", body).also { leaseOf(it, queueId) }
        }
        /** Take over without a playback (the Mac's Play here then writes playing). */
        fun takeOver(queueId: String): Answer = play(queueId, takeover = true)
        fun moveTo(queueId: String, index: Int, positionMs: Long = 0, ttlMs: Long? = null): Answer {
            val q = queue(queueId)!!
            return call("PATCH", "queues/$queueId/playback", """{"kind":"track","cause":"jump","currentIndex":$index,"songId":${str(q.items[index])},""" +
                """"positionMs":$positionMs,"state":"playing"${ttlMs?.let { ""","ttlMs":$it""" } ?: ""}}""", lease(queueId))
        }
        fun seek(queueId: String, positionMs: Long): Answer =
            call("PATCH", "queues/$queueId/playback", """{"kind":"seek","positionMs":$positionMs}""", lease(queueId))
        fun pause(queueId: String): Answer =
            call("PATCH", "queues/$queueId/playback", """{"kind":"state","state":"paused"}""", lease(queueId))
                .also { if (it.status == 200) leases.remove(queueId) }
        fun finish(queueId: String): Answer =
            call("PATCH", "queues/$queueId/playback", """{"kind":"state","state":"stopped","finished":true,"release":true}""", lease(queueId))
                .also { if (it.status == 200) leases.remove(queueId) }
        /** `PUT` the whole list on the current version. */
        fun edit(queueId: String, items: List<String>, currentIndex: Int = 0, positionMs: Long = 0): Answer {
            val q = queue(queueId)!!
            return call("PUT", "queues/$queueId", """{"items":[${items.joinToString(",") { str(it) }}],"currentIndex":$currentIndex,"positionMs":$positionMs}""",
                mapOf("If-Match" to "\"${q.version}\""))
        }
        /** `DELETE /queues/{id}?force=true` on the current version. */
        fun delete(queueId: String): Answer = call("DELETE", "queues/$queueId", "", mapOf("If-Match" to "\"${queue(queueId)!!.version}\""),
            mapOf("force" to "true"))
        private fun call(method: String, path: String, body: String, lease: String?) =
            call(method, path, body, lease?.let { mapOf("Segno-Lease" to it) } ?: emptyMap())
    }

    // ---- in-process HTTP ----

    /**
     * An OkHttp client for [deviceId] whose every `/api/v1/queues…` and `/api/v1/live…` call is answered by this
     * fake on the calling thread (no socket, no dispatcher thread), so a [io.github.segno_app.core.segno.SegnoClient] on it can run
     * under virtual time. Other paths answer `404`. [offline]: no answer.
     */
    fun client(deviceId: String, deviceName: String): OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher(DirectExecutor))
        .addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath.substringAfter("/api/v1/")
            if (offline) { unanswered += "${request.method} $path"; throw IOException("synthetic: offline") }
            val body = request.body?.let { b -> okio.Buffer().also { b.writeTo(it) }.readUtf8() }.orEmpty()
            val query = request.url.queryParameterNames.associateWith { request.url.queryParameter(it).orEmpty() }
            val headers = request.headers.names().associateWith { request.header(it)!! }
            val answer = handle(deviceId, deviceName, request.method, path, query, headers, body)
            response(request, answer)
        }).build()

    /** The OkHttp answer for [answer] (problem+json bodies, `ETag`, `Segno-Server-Time`). */
    fun response(request: okhttp3.Request, answer: Answer): Response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .code(answer.status).message("synthetic")
        .header("Segno-Server-Time", now().toString())
        .apply { answer.etag?.let { header("ETag", it) } }
        .body(answer.body.toResponseBody((if (answer.status >= 400) "application/problem+json" else "application/json").toMediaType()))
        .build()

    private object DirectExecutor : AbstractExecutorService() {
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() {}
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    companion object {
        /** §7.9.8 a routed command's `expiresAt` after it was sent: 1 s less than `resultTimeoutMs`. */
        private const val COMMAND_TTL_MS = 5_000L
        /** §7.6 `cause` of a track write. */
        private val TRACK_CAUSES = setOf("auto", "next", "previous", "jump", "repeat", "resume")
        private val TIME = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(java.time.ZoneOffset.UTC)
        /** §2.10 RFC 3339 UTC with ms (fixed width, so server timestamps order as strings). */
        fun time(ms: Long): String = TIME.format(java.time.Instant.ofEpochMilli(ms))
        private fun str(value: String) = JsonPrimitive(value).toString()
        private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
        private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.longOrNull
        private fun JsonObject.bool(key: String) = (this[key] as? JsonPrimitive)?.booleanOrNull
        private fun JsonObject.ids(key: String) = (this[key] as? JsonArray)?.map { (it as JsonPrimitive).content }
        private fun problem(status: Int, code: String, current: String? = null, lease: String? = null) = Answer(status,
            """{"type":"urn:segno:problem:$code","title":"synthetic","status":$status,"code":"$code"""" +
                (current?.let { ""","current":$it,"currentKind":"queue"""" } ?: "") + (lease?.let { ""","lease":$it""" } ?: "") + "}")
    }
}
