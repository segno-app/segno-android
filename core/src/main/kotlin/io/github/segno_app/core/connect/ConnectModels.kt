package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.SegnoQueue
import kotlinx.serialization.Serializable

// Segno Connect v2 wire models. Unknown members are ignored; decoding is tolerant.

/** Active player currently holding playback on the server (`live.activePlayer`). */
@Serializable
data class ActivePlayer(
    val deviceId: String,
    val deviceName: String = "",
    val expiresAt: String? = null,
    val activationKind: String = "play",
)

/** One of the user's signed-in devices (`live.devices[]`). */
@Serializable
data class LiveDevice(
    val deviceId: String,
    val deviceName: String = "",
    val platform: String? = null,
    val online: Boolean = false,
    val isHolder: Boolean = false,
    /** Device last reported `player=1`: only playable devices can be picked in "Play on". */
    val canPlay: Boolean = false,
    /** Device icon kind: `phone`, `tablet`, `laptop`, `desktop`, `car`, `web`, `other`. */
    val kind: String = "other",
)

/** Where Play goes when nothing is actively playing (`live.playTarget`). */
@Serializable
data class PlayTarget(
    val deviceId: String? = null,
    val deviceName: String? = null,
    val reason: String = HERE,
) {
    val here: Boolean get() = reason == HERE || deviceId == null
    companion object { const val HERE = "here"; const val LAST_PLAYER = "lastPlayer" }
}

/** Connect v2 `GET /api/v1/live` and `live.updated` payload. */
@Serializable
data class LiveSnapshot(
    val liveRevision: Long = 0,
    val serverTime: String? = null,
    val liveQueueId: String? = null,
    val queue: SegnoQueue? = null,
    val activePlayer: ActivePlayer? = null,
    val devices: List<LiveDevice> = emptyList(),
    val playTarget: PlayTarget? = null,
    /** Optional display-only last player info (null in Connect v2). */
    val lastPlayer: LastPlayer? = null,
    /** The Auto-DJ station Segno switches to when the live queue runs out; null if none. */
    val endOfQueue: EndOfQueue? = null,
    /** The album of the live queue's current whole-album run while active/paused. */
    val nowPlayingAlbumId: String? = null,
)

/** Display-only last player metadata (optional / null in Connect v2). */
@Serializable
data class LastPlayer(
    val deviceId: String,
    val deviceName: String? = null,
    val platform: String? = null,
    val kind: String? = null,
    val online: Boolean = false,
    val state: String? = null,
    val since: String? = null,
) {
    val shownState: String? get() = when (state) {
        PLAYING, PAUSED, DROPPED, null -> state
        else -> PAUSED
    }

    companion object { const val PLAYING = "playing"; const val PAUSED = "paused"; const val DROPPED = "dropped" }
}

/** Auto-DJ station that follows the live queue when it finishes. */
@Serializable
data class EndOfQueue(val stationId: String, val name: String? = null)

/** Connect v2 command result returned by [LiveCommands] / [ConnectMachine]. */
sealed interface Outcome {
    data class Applied(val live: LiveSnapshot? = null, val queue: SegnoQueue? = live?.queue) : Outcome
    /** Status 0 means no answer (network/timeout). */
    data class Failed(val status: Int, val code: String?) : Outcome
}

/** `userdata.updated` side-channel event for album ratings and play counts. */
data class UserdataUpdate(
    val kind: String,
    val id: String,
    val rating: Int?,
    val starredAt: String? = null,
    val by: io.github.segno_app.core.queues.DeviceRef? = null,
    val playCount: Int? = null,
    val lastPlayedAt: String? = null,
    val lastStartedAt: String? = null,
)
