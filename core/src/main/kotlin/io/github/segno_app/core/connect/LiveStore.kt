package io.github.segno_app.core.connect

import io.github.segno_app.core.segno.SegnoMapping
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/**
 * Connect v2 live state rendered by all UI screens while Connect is active.
 * Persisted per account so cold starts draw the last known state ("catching up").
 */
data class LiveState(
    val snapshot: LiveSnapshot? = null,
    val anchorMs: Long = 0,
    val anchorAtMs: Long = 0,
    val connected: Boolean = false,
    /** No `live.updated` yet on this connection (or restored from disk). */
    val catchingUp: Boolean = true,
    val lostAtMs: Long? = null,
    /** Counts socket openings in this process so reconnect transitions are observable. */
    val opens: Long = 0,
) {
    val queue get() = snapshot?.queue
    val activePlayer get() = snapshot?.activePlayer

    /** Another device is currently the active player and playing. */
    fun playingElsewhere(deviceId: String): Boolean = queue?.let { q ->
        q.state == PLAYING && activePlayer?.deviceId.let { it != null && it != deviceId }
    } == true

    /** This device is currently the server's active player. */
    fun holder(deviceId: String): Boolean = activePlayer?.deviceId == deviceId

    /** Home's playing album badge (`nowPlayingAlbumId`). */
    val playingAlbumId: String? get() = if (catchingUp || stale) null else snapshot?.nowPlayingAlbumId
    val stale: Boolean get() = lostAtMs != null

    /** Extrapolated live position at [nowMs] (elapsed monotonic clock). */
    fun positionAt(nowMs: Long): Long {
        val q = queue ?: return 0
        val advancing = q.state == PLAYING && activePlayer != null && !catchingUp
        val until = lostAtMs ?: nowMs
        val p = if (advancing) anchorMs + (until - anchorAtMs).coerceAtLeast(0) else anchorMs
        val d = q.now?.durationMs ?: 0
        return if (d > 0) p.coerceIn(0, d) else p.coerceAtLeast(0)
    }

    companion object { const val PLAYING = "playing" }
}

/** Pure inputs for [LiveStore.reduce]. */
sealed interface LiveInput {
    data object Opened : LiveInput
    data object Dropped : LiveInput
    data class ContactLost(val lastContactAtMs: Long) : LiveInput
    data class Updated(val snapshot: LiveSnapshot, val receivedAtMs: Long) : LiveInput
    data class Userdata(val update: UserdataUpdate) : LiveInput
    data object Reset : LiveInput
}

class LiveStore(
    private val persist: (String?) -> Unit = {},
    restored: String? = null,
) {
    private val mutable = MutableStateFlow(restore(restored))
    val state: StateFlow<LiveState> = mutable.asStateFlow()

    fun load(saved: String?) { mutable.value = restore(saved).copy(opens = mutable.value.opens) }

    fun apply(input: LiveInput) {
        val before = mutable.value
        val after = reduce(before, input)
        if (after == before) return
        mutable.value = after
        if (after.snapshot != before.snapshot || after.anchorMs != before.anchorMs) persist(encode(after))
    }

    @Serializable
    private data class Persisted(val snapshot: LiveSnapshot, val anchorMs: Long)

    companion object {
        private val json = SegnoMapping.json

        fun reduce(s: LiveState, input: LiveInput): LiveState = when (input) {
            LiveInput.Opened -> s.copy(connected = true, catchingUp = true, opens = s.opens + 1)
            LiveInput.Dropped -> s.copy(connected = false)
            is LiveInput.ContactLost -> if (s.connected || s.lostAtMs != null) s else s.copy(lostAtMs = input.lastContactAtMs)
            is LiveInput.Updated -> {
                val hydrated = input.snapshot.copy(queue = input.snapshot.queue?.hydrate())
                val q = hydrated.queue
                s.copy(
                    snapshot = hydrated,
                    anchorMs = q?.resolvedPositionMs ?: 0,
                    anchorAtMs = input.receivedAtMs,
                    catchingUp = false,
                    lostAtMs = null,
                )
            }
            is LiveInput.Userdata -> patchRatings(s, input.update)
            LiveInput.Reset -> LiveState(opens = s.opens)
        }

        private fun patchRatings(s: LiveState, u: UserdataUpdate): LiveState {
            val q = s.snapshot?.queue ?: return s
            val now = q.now ?: return s
            val patched = when {
                u.kind == "album" && u.id == now.albumId -> now.copy(albumRating = u.rating ?: now.albumRating)
                else -> return s
            }
            return s.copy(snapshot = s.snapshot.copy(queue = q.copy(now = patched)))
        }

        fun encode(s: LiveState): String? = s.snapshot?.let { json.encodeToString(Persisted.serializer(), Persisted(it, s.anchorMs)) }

        fun restore(text: String?): LiveState {
            val p = text?.let { try { json.decodeFromString(Persisted.serializer(), it) } catch (_: Exception) { null } } ?: return LiveState()
            val hydrated = p.snapshot.copy(queue = p.snapshot.queue?.hydrate())
            return LiveState(snapshot = hydrated, anchorMs = p.anchorMs, anchorAtMs = 0, catchingUp = true)
        }
    }
}
