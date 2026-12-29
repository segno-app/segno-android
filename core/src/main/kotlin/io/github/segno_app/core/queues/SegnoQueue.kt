package io.github.segno_app.core.queues

import kotlinx.serialization.Serializable

// Connect v2 queue models. Unknown members are ignored and an unknown `state` reads as `paused`.

/** `{deviceId, deviceName}` in `updatedBy`, `createdBy`, `playedBy`. */
@Serializable
data class DeviceRef(val deviceId: String? = null, val deviceName: String? = null)

/** Connect v2 queue entry (`entries[]`). */
@Serializable
data class SegnoQueueEntry(
    val entryId: String,
    val songId: String,
    val albumId: String? = null,
    val durationMs: Long? = null,
)

/** Connect v2 playback cursor (`playback`). */
@Serializable
data class SegnoPlaybackRef(
    val entryId: String = "",
    val songId: String = "",
    val index: Int = 0,
    val positionMs: Long = 0,
    val playInstanceId: String = "",
)

/**
 * QueueRun (`GET /queues?include=runs`): album blocks (`count >= 3`) and single songs (`count == 1`, with `title`);
 * `albumId` null for missing songs.
 */
@Serializable
data class QueueRun(
    val albumId: String? = null,
    val albumName: String? = null,
    val artistName: String? = null,
    val cover: RunCover? = null,
    val start: Int,
    val count: Int,
    val title: String? = null,
) {
    @Serializable data class RunCover(val id: String)
}

/**
 * Connect v2 Queue / QueueSummary.
 *
 * Wire responses carry `entries` + `playback` + `itemsVersion` (and may omit `entries` when `itemsOmitted` is true).
 * Compatibility properties ([resolvedItems], [resolvedAlbumIds], [resolvedIndex], [resolvedPositionMs]) and
 * [hydrate] keep UI screens and existing helpers working seamlessly without duplicating queue state.
 */
@Serializable
data class SegnoQueue(
    val id: String,
    val name: String = "",
    val itemsVersion: Long = 0,
    val entries: List<SegnoQueueEntry>? = null,
    val itemsOmitted: Boolean = false,
    val playback: SegnoPlaybackRef? = null,
    val itemCount: Int = 0,
    val positionMsAt: Long? = null,
    val state: String = "paused",
    val finished: Boolean = false,
    val version: Long = 0,
    val updatedAt: String? = null,
    val updatedBy: DeviceRef? = null,
    val playedAt: String? = null,
    val playedBy: DeviceRef? = null,
    val createdAt: String? = null,
    val createdBy: DeviceRef? = null,
    val station: String? = null,
    val playlistId: String? = null,
    val runs: List<QueueRun>? = null,
    val now: QueueNow? = null,
    val shuffle: Boolean = false,
    val repeat: String = "off",
    // Legacy/hydrated compatibility fields populated by [hydrate] or legacy fixtures.
    val items: List<String>? = null,
    val albumIds: List<String?>? = null,
    val currentIndex: Int = 0,
    val positionMs: Long = 0,
) {
    /** Song IDs in queue order, preferring Connect v2 `entries`. */
    val resolvedItems: List<String>? get() = entries?.map { it.songId } ?: items

    /** Album IDs parallel to [resolvedItems]. */
    val resolvedAlbumIds: List<String?>? get() = entries?.map { it.albumId } ?: albumIds

    /** Current cursor index, preferring Connect v2 `playback.index`. */
    val resolvedIndex: Int get() = playback?.index ?: currentIndex

    /** Current extrapolated position in ms. */
    val resolvedPositionMs: Long get() = positionMsAt ?: playback?.positionMs ?: positionMs

    /** Effective item count. */
    val resolvedItemCount: Int get() = entries?.size ?: items?.size ?: itemCount

    /** Effective version key for UI diffing (monotonic across both item edits and playback updates). */
    val resolvedVersion: Long get() = maxOf(version, itemsVersion)

    /** Returns the Connect v2 `entryId` at [index], or null if unavailable. */
    fun entryIdAt(index: Int): String? = entries?.getOrNull(index)?.entryId

    /**
     * Fills `entries` from [cachedEntries] when `itemsOmitted` is true, and synchronizes compatibility
     * fields (`items`, `albumIds`, `currentIndex`, `positionMs`, `itemCount`) so callers see a complete queue.
     */
    fun hydrate(cachedEntries: List<SegnoQueueEntry>? = null): SegnoQueue {
        val fullEntries = entries ?: cachedEntries
        val songList = fullEntries?.map { it.songId } ?: items
        val albumList = fullEntries?.map { it.albumId } ?: albumIds
        val idx = playback?.index ?: currentIndex
        val pos = playback?.positionMs ?: positionMsAt ?: positionMs
        return copy(
            entries = fullEntries,
            itemsOmitted = fullEntries == null && itemsOmitted,
            items = songList,
            albumIds = albumList,
            currentIndex = idx,
            positionMs = pos,
            itemCount = if (itemCount > 0) itemCount else (songList?.size ?: 0),
        )
    }
}

/** Connect v2 `now` display block. Every field may be missing. */
@Serializable
data class QueueNow(
    val songId: String? = null,
    val title: String? = null,
    val artistName: String? = null,
    val artistId: String? = null,
    val albumId: String? = null,
    val albumName: String? = null,
    val year: Int? = null,
    val cover: QueueRun.RunCover? = null,
    val durationMs: Long? = null,
    val albumRating: Int? = null,
)

/** `GET /queues/{id}?include=songs`: the queue and its songs by id (missing songs are left out of [songs]). */
data class QueueWithSongs(val queue: SegnoQueue, val songs: Map<String, io.github.segno_app.core.model.Song>)

/** A queue read's [value] with [serverTimeMs], the `Segno-Server-Time` header, null when absent. */
data class Dated<out T>(val value: T, val serverTimeMs: Long?)
