package io.github.segno_app.core.queues

import kotlinx.serialization.Serializable

// §7.1, §7.2, §10.1: the queue objects as Segno sends them. Unknown members are ignored and an unknown `state`
// reads as `paused` (§2.6).

/** `{deviceId, deviceName}` in `updatedBy`, `createdBy`, `playedBy` (§7.1). */
@Serializable
data class DeviceRef(val deviceId: String? = null, val deviceName: String? = null)

/** §7.1 Lease. [leaseId] is sent only to its holder; others see null. */
@Serializable
data class Lease(
    val leaseId: String? = null, val deviceId: String? = null, val deviceName: String? = null,
    val grantedAt: String? = null, val expiresAt: String? = null,
    /** Segno Connect §2.4: how often the holder heartbeats while playing (every grant carries it). */
    val renewMs: Long? = null,
)

/**
 * §7.1 QueueRun (`queues: 2`, `fields=runs`; `queues: 8`, BP-Q-07): album blocks ([count] ≥ 3) and single songs ([count] 1,
 * with [title]); [albumId] null for missing songs. [QueueWords.albumRuns] joins them into album runs.
 */
@Serializable
data class QueueRun(
    val albumId: String? = null, val albumName: String? = null, val artistName: String? = null, val cover: RunCover? = null,
    val start: Int, val count: Int, val title: String? = null,
) {
    @Serializable data class RunCover(val id: String)
}

/**
 * §7.1 Queue; a QueueSummary when [items] is null (`GET /queues` without `fields=items`). [playedAt]/[playedBy]: `queues: 3`,
 * null until first played. [station]: §10.1, absent on a plain queue.
 */
@Serializable
data class SegnoQueue(
    val id: String,
    val name: String = "",
    val items: List<String>? = null,
    val itemCount: Int = 0,
    val currentIndex: Int = 0,
    val currentSongId: String? = null,
    val positionMs: Long = 0,
    val positionAt: String? = null,
    val state: String = "paused",
    val finished: Boolean = false,
    val version: Long,
    val updatedAt: String? = null,
    val updatedBy: DeviceRef? = null,
    val playedAt: String? = null,
    val playedBy: DeviceRef? = null,
    val lease: Lease? = null,
    val createdAt: String? = null,
    val createdBy: DeviceRef? = null,
    val station: String? = null,
    /** `queues: 4`: the playlist the queue was loaded from (`load {playlistId}`); absent on any other queue (§7.1, BP-Q-04). */
    val playlistId: String? = null,
    val runs: List<QueueRun>? = null,
    /** Segno Connect §2.15: each item's album id (null: a missing song), parallel to [items]. */
    val albumIds: List<String?>? = null,
    /** Segno Connect §2.2: [positionMs] extrapolated to when Segno rendered the object. */
    val positionMsAt: Long? = null,
    /** Segno Connect §2.3: the song at `items[currentIndex]` (null for an empty queue). */
    val now: QueueNow? = null,
    /** Segno Connect §2.15: the live queue's modes, owned by Segno. */
    val shuffle: Boolean = false,
    val repeat: String = "off",
)

/** Segno Connect §2.3 `now`. Every field may be missing. */
@Serializable
data class QueueNow(
    val songId: String? = null, val title: String? = null, val artistName: String? = null, val albumId: String? = null,
    val albumName: String? = null, val cover: QueueRun.RunCover? = null, val durationMs: Long? = null,
    val albumRating: Int? = null, val albumStarredAt: String? = null, val songRating: Int? = null, val songStarredAt: String? = null,
)

/** §7.2 `GET /queues/{id}?include=songs`: the queue and its songs by id (missing songs are left out of [songs]). */
data class QueueWithSongs(val queue: SegnoQueue, val songs: Map<String, io.github.segno_app.core.model.Song>)

/** A queue read's [value] with [serverTimeMs], the `Segno-Server-Time` header (§2.2), null when absent. */
data class Dated<out T>(val value: T, val serverTimeMs: Long?)
