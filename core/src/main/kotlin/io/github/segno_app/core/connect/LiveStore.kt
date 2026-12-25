package io.github.segno_app.core.connect

import io.github.segno_app.core.segno.SegnoMapping
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/**
 * Segno Connect: the one live state every screen renders while Connect is active (spec §3 step 1). Fed by
 * `live.updated` (plus `userdata.updated` for the `now` ratings) and the link's contact; persisted (last value), so a
 * cold start or a slow return draws the last known state ("catching up"), never an old local queue (lessons 1, 2).
 *
 * [anchorMs] is the position at [anchorAtMs] (the phone's elapsed clock): `positionMsAt` of the last view, taken when it
 * arrived. [lostAtMs]: contact lost then (no frame for 2 × heartbeat): time stops there.
 */
data class LiveState(
    val snapshot: LiveSnapshot? = null,
    val anchorMs: Long = 0,
    val anchorAtMs: Long = 0,
    val connected: Boolean = false,
    /** No `live.updated` yet on this connection (or restored from disk): the last known state is shown as it was. */
    val catchingUp: Boolean = true,
    val lostAtMs: Long? = null,
    /** The last command this device sent that Segno reported as not done (§2.9), for "Mac did not respond". */
    val failed: CommandResult? = null,
    /** How many times the socket opened in this process (kept across sign-out), so each reopening is seen. */
    val opens: Long = 0,
) {
    val queue get() = snapshot?.queue
    /** Another device holds the live queue's lease and plays it. */
    fun playingElsewhere(deviceId: String): Boolean = queue?.let { q ->
        q.state == PLAYING && q.lease?.deviceId.let { it != null && it != deviceId } } == true
    fun holder(deviceId: String): Boolean = queue?.lease?.deviceId == deviceId
    /**
     * BP-CONN-28: Home's playing marker, Segno's `nowPlayingAlbumId` (§7.9.3): the album Recently Played marks as playing
     * and Continue Listening leaves out. A view restored and catching up, or with contact lost, says nothing (an old
     * session's glyph).
     */
    val playingAlbumId: String? get() = if (catchingUp || stale) null else snapshot?.nowPlayingAlbumId
    val stale: Boolean get() = lostAtMs != null

    /** The live position at [nowMs] (elapsed clock): advancing while the holder plays and contact holds, capped. */
    fun positionAt(nowMs: Long): Long {
        val q = queue ?: return 0
        val advancing = q.state == PLAYING && q.lease != null && !catchingUp
        val until = lostAtMs ?: nowMs
        val p = if (advancing) anchorMs + (until - anchorAtMs).coerceAtLeast(0) else anchorMs
        val d = q.now?.durationMs ?: 0
        return if (d > 0) p.coerceIn(0, d) else p.coerceAtLeast(0)
    }

    companion object { const val PLAYING = "playing" }
}

/** What changes the live state. Pure input for [LiveStore.reduce]. */
sealed interface LiveInput {
    data object Opened : LiveInput
    /** The socket dropped; contact counts as lost only after [ContactLost] (2 × heartbeat later). */
    data object Dropped : LiveInput
    data class ContactLost(val lastContactAtMs: Long) : LiveInput
    data class Updated(val snapshot: LiveSnapshot, val receivedAtMs: Long) : LiveInput
    data class Userdata(val update: UserdataUpdate) : LiveInput
    data class Result(val result: CommandResult) : LiveInput
    /** Signed out: nothing is kept. */
    data object Reset : LiveInput
}

class LiveStore(
    private val persist: (String?) -> Unit = {},
    restored: String? = null,
) {
    private val mutable = MutableStateFlow(restore(restored))
    val state: StateFlow<LiveState> = mutable.asStateFlow()

    /** Another account's (or no) saved view: replaces the state, without persisting it again. */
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
        /** The persisted view: Segno's reading flags (ignoreUnknownKeys, coerceInputValues, explicitNulls = false). */
        private val json = SegnoMapping.json

        fun reduce(s: LiveState, input: LiveInput): LiveState = when (input) {
            LiveInput.Opened -> s.copy(connected = true, catchingUp = true, opens = s.opens + 1)
            LiveInput.Dropped -> s.copy(connected = false)
            is LiveInput.ContactLost -> if (s.connected || s.lostAtMs != null) s else s.copy(lostAtMs = input.lastContactAtMs)
            is LiveInput.Updated -> {
                val q = input.snapshot.queue
                s.copy(snapshot = input.snapshot, anchorMs = q?.positionMsAt ?: q?.positionMs ?: 0,
                    anchorAtMs = input.receivedAtMs, catchingUp = false, lostAtMs = null)
            }
            is LiveInput.Userdata -> patchRatings(s, input.update)
            is LiveInput.Result -> if (input.result.done) (if (s.failed?.commandId == input.result.commandId) s.copy(failed = null) else s)
                else s.copy(failed = input.result)
            LiveInput.Reset -> LiveState(opens = s.opens)
        }

        /** A rating or star of the album or song in `now` (§2.10): shown at once (Segno also sends `live.updated`). */
        private fun patchRatings(s: LiveState, u: UserdataUpdate): LiveState {
            val q = s.snapshot?.queue ?: return s
            val now = q.now ?: return s
            val patched = when {
                u.kind == "album" && u.id == now.albumId -> now.copy(albumRating = u.rating ?: now.albumRating, albumStarredAt = u.starredAt)
                u.kind == "song" && u.id == now.songId -> now.copy(songRating = u.rating ?: now.songRating, songStarredAt = u.starredAt)
                else -> return s
            }
            return s.copy(snapshot = s.snapshot.copy(queue = q.copy(now = patched)))
        }

        fun encode(s: LiveState): String? = s.snapshot?.let { json.encodeToString(Persisted.serializer(), Persisted(it, s.anchorMs)) }

        /** A restored view is frozen at its last place and catching up until the first `live.updated`. */
        fun restore(text: String?): LiveState {
            val p = text?.let { try { json.decodeFromString(Persisted.serializer(), it) } catch (_: Exception) { null } } ?: return LiveState()
            return LiveState(snapshot = p.snapshot, anchorMs = p.anchorMs, anchorAtMs = 0, catchingUp = true)
        }
    }
}
