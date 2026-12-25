package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.DeviceRef
import io.github.segno_app.core.queues.Lease
import io.github.segno_app.core.queues.SegnoQueue
import kotlinx.serialization.Serializable

// Segno Connect (API §7.9): the live view, the commands and their answers, and what
// Segno routes to the device that plays. Unknown members are ignored (§2.6); decoding is tolerant.

/** §2.3 one of the user's signed-in devices. */
@Serializable
data class LiveDevice(
    val deviceId: String,
    val deviceName: String = "",
    val platform: String? = null,
    val online: Boolean = false,
    val isHolder: Boolean = false,
    /** §7.9.17 the device last reported `player=1`: only these can be picked; Segno never routes Play or transfers to the others. */
    val canPlay: Boolean = false,
    /** How the device shows, as it reported itself: `phone`, `tablet`, `laptop`, `desktop`, `car`, `web`, `other`. */
    val kind: String = "other",
)

/** §2.7 where Play goes now: [reason] `lastPlayer` names a device, `here` means whoever presses Play. */
@Serializable
data class PlayTarget(val deviceId: String? = null, val deviceName: String? = null, val reason: String = HERE) {
    val here: Boolean get() = reason == HERE || deviceId == null
    companion object { const val HERE = "here"; const val LAST_PLAYER = "lastPlayer" }
}

/** §2.3 `GET /live` and `live.updated`: the user's one live queue and where it plays. */
@Serializable
data class LiveSnapshot(
    val liveQueueId: String? = null,
    val queue: SegnoQueue? = null,
    val devices: List<LiveDevice> = emptyList(),
    val playTarget: PlayTarget? = null,
    /** §7.9.3: who played the live queue last and what it does now. Display only: Play goes by [playTarget]. */
    val lastPlayer: LastPlayer? = null,
    /** §7.9.12: the station Segno switches to when the live queue runs out; null: nothing follows. */
    val endOfQueue: EndOfQueue? = null,
    /** §7.9.7: when the paused play target's resume window ends (ISO 8601); null outside one. */
    val resumeWindowEndsAt: String? = null,
    /** §7.9.3: the album of the live queue's current whole-album run while it plays or is paused inside the resume window (BP-CONN-22). */
    val nowPlayingAlbumId: String? = null,
)

/**
 * §7.9.3 `lastPlayer`: kept while the device is offline and after its lease ran out, until another device
 * plays; null once the live queue is finished, cleared or deleted. Display only, never where Play goes.
 */
@Serializable
data class LastPlayer(
    val deviceId: String,
    val deviceName: String? = null,
    val platform: String? = null,
    val kind: String? = null,
    val online: Boolean = false,
    /** `playing` | `paused` | `dropped` (Segno ended its lease while the queue played). */
    val state: String? = null,
    /** When it entered [state] (RFC 3339 UTC). */
    val since: String? = null,
) {
    /** [state], an unknown value as `paused` (§2.6); null: not known. */
    val shownState: String? get() = when (state) {
        PLAYING, PAUSED, DROPPED, null -> state
        else -> PAUSED
    }

    companion object { const val PLAYING = "playing"; const val PAUSED = "paused"; const val DROPPED = "dropped" }
}

/** §7.9.12 `endOfQueue`: the station that follows the live queue; Now Playing's Up next card names it on the last song. */
@Serializable
data class EndOfQueue(val stationId: String, val name: String? = null)

/** §2.8 `queue.command`: Segno routes a control to this device (the holder or the play target). */
data class QueueCommand(
    val commandId: String,
    val queueId: String?,
    val action: String,
    /** The queue version Segno wrote for the command: read at least that one. */
    val version: Long?,
    val index: Int? = null,
    val positionMs: Long? = null,
    val songId: String? = null,
    val reason: String? = null,
    /** `stop`: the lease it takes away; a holder of another lease by now ignores the stop (§7.9.8). */
    val leaseId: String? = null,
    /** Present when Segno granted or moved this device's lease: use it from now on. */
    val lease: Lease? = null,
    /** `takeover`: the place to play. */
    val playback: Playback? = null,
    val from: DeviceRef? = null,
    val expiresAtMs: Long? = null,
) {
    data class Playback(val currentIndex: Int?, val songId: String?, val positionMs: Long?)

    /** A replay after a reconnect: its `expiresAt` is before the envelope's `serverTime` (§2.8). */
    fun expired(serverTimeMs: Long?): Boolean = expiresAtMs != null && serverTimeMs != null && expiresAtMs < serverTimeMs

    companion object {
        const val STOP = "stop"; const val PLAY = "play"; const val PAUSE = "pause"; const val NEXT = "next"
        const val PREVIOUS = "previous"; const val SEEK = "seek"; const val JUMP = "jump"; const val LOAD = "load"
        const val ITEMS = "items"; const val SWITCH = "switch"; const val TAKEOVER = "takeover"
    }
}

/** §2.5 every command answer: [Sent] wait for `live.updated`, [PlayHere] play now with the lease, [Applied] nothing. */
sealed interface Outcome {
    val commandId: String?
    /** [queue]: the live queue the answer carries (§7.9.5; a `load` routed to the play target names its new queue). */
    data class Sent(override val commandId: String?, val target: DeviceRef?, val queue: SegnoQueue? = null) : Outcome
    data class PlayHere(override val commandId: String?, val lease: Lease, val queue: SegnoQueue) : Outcome
    data class Applied(override val commandId: String?, val queue: SegnoQueue?) : Outcome
    /**
     * A refusal: [status] and [code] (`empty_queue`, `index_mismatch`, `single_release`,
     * `device_offline`, …). [current] the full queue when Segno sent one (take it; never re-send a list).
     * Status 0: no answer (network).
     */
    data class Failed(override val commandId: String?, val status: Int, val code: String?, val current: SegnoQueue? = null) : Outcome
}

/** §2.9 the result of a command this device sent, as `command.done` / `command.failed` report it. */
data class CommandResult(val commandId: String, val done: Boolean, val reason: String?, val by: DeviceRef?)

/** §2.10 `userdata.updated` of another device. */
data class UserdataUpdate(val kind: String, val id: String, val rating: Int?, val starredAt: String?, val by: DeviceRef?,
    /** After a live play (§2.13): the new play count and time; null for a rating or star write. */
    val playCount: Int? = null, val lastPlayedAt: String? = null,
    /** BP-CONN-28: after an album start (or its listen), the album's new `lastStartedAt` (§4.5). */
    val lastStartedAt: String? = null)
