package io.github.segno_app.core.segno

import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.store.IdxPlaylistSongRow
import io.github.segno_app.store.IndexDao
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * ADR-014 §6: the app's own writes to Segno, laid into the index (`idx_*`) so the screens' `Flow`s redraw.
 *
 * - Album rating (§5.5): the new value goes into `idx_albums.rating` first, then the server is called; success stores
 *   the server's `rating` and asks for a sync; a failure puts the previous value back and rethrows.
 * - Playlists (§5.3): create and append with an `Idempotency-Key` (append without `If-Match`), rename (`PATCH`),
 *   remove (`PUT` of the visible list minus one position) and delete with `If-Match: "<version>"` from the index row. A
 *   `2xx` writes the answer into the index (create and `PUT`: the list sent; append: the sent ids after the stored
 *   list) and asks for a sync, unless the index already holds that version or a later one; the feed's upsert is the final
 *   word. A `409`/`412` whose `current` was written by
 *   [deviceId] at the expected version and shows the change is a success (§2.8; never for a delete); any other is written into the index and answered
 *   [PlaylistWrite.Conflict], with nothing re-applied. Other failures throw.
 */
class IndexWrites(
    private val client: SegnoClient,
    private val store: LibraryStore,
    /** This install's device id (`DeviceIdentity`), the `updatedBy.deviceId` of the app's own playlist writes. */
    private val deviceId: String,
    /** Asks the session's `LibrarySync` for a run (`LibrarySyncHost`). */
    private val requestSync: () -> Unit,
) {
    /**
     * Segno Connect §2.10/§2.13 `userdata.updated`: the album, song or artist row at once. With [playCount] (after a live
     * play) the play columns; else only the rating of an album (stars come with the change feed). BP-CONN-28: an album
     * start carries [lastStartedAt], which moves the album's last start (Recently Played); a missing or unreadable time
     * keeps the stored one (the feed stays the final word).
     */
    suspend fun applyUserdata(kind: String, id: String, rating: Int?, starredAt: String?, playCount: Int?, lastPlayedAt: String?,
        lastStartedAt: String? = null) {
        store.transact { db ->
            val dao = db.index()
            if (playCount != null && rating != null) {
                val starred = epochMs(starredAt); val played = epochMs(lastPlayedAt)
                when (kind) {
                    "song" -> dao.songUserData(id, rating, starred, playCount, played)
                    "album" -> dao.albumPlayData(id, rating, starred, playCount, played)
                    "artist" -> dao.artistPlayData(id, rating, starred, playCount, played)
                }
            } else if (kind == "album" && rating != null) dao.setAlbumRating(id, rating)
            if (kind == "album") epochMs(lastStartedAt)?.let { dao.setAlbumStarted(id, it) }
        }
    }

    /**
     * BP-CONN-28 `resume.updated` (the full point, §8): the album's `idx_resume` row in place, unless the stored one is
     * newer (a replayed event after the feed brought a later move). Playlist points are not kept.
     */
    suspend fun applyResume(point: ResumePoint) {
        if (point.kind != "album" || point.targetId.isEmpty()) return
        store.transact { db ->
            val dao = db.index()
            val at = epochMs(point.updatedAt)
            val stored = dao.resume(point.targetId)?.updatedAt
            if (stored != null && (at == null || at < stored)) return@transact
            dao.upsertResume(LibrarySync.resumeRow(point.targetId, point, epoch(dao)))
        }
    }

    /** BP-CONN-28 `resume.deleted`: the album's point is gone (a listen, its songs forgotten). */
    suspend fun deleteResume(kind: String, targetId: String) {
        if (kind == "album") store.transact { it.index().deleteResume(targetId) }
    }

    /** Returns the server's value. */
    suspend fun rateAlbum(id: String, rating: Int): Int {
        val previous = store.transact { db -> db.index().albumRating(id).also { db.index().setAlbumRating(id, rating) } }
        val stored = try {
            client.rateAlbum(id, rating)
        } catch (e: Throwable) {
            // Also on cancellation: the screens must not keep a value the server may not have.
            if (previous != null) withContext(NonCancellable) { runCatching { store.transact { it.index().setAlbumRating(id, previous) } } }
            throw e
        }
        store.transact { it.index().setAlbumRating(id, stored) }
        requestSync()
        return stored
    }

    /** [idempotencyKey]: one UUID per user action, the same on its retries. */
    suspend fun createPlaylist(name: String, songIds: List<String>, idempotencyKey: String): PlaylistWrite {
        val answer = client.createPlaylist(name, songIds, idempotencyKey)
        val id = answer.str("id") ?: throw SegnoError.Decoding()
        store.transact { db -> if (newer(db.index(), id, answer)) LibrarySync.putPlaylist(db.index(), answer, epoch(db.index()), songIds) }
        requestSync()
        return PlaylistWrite.Done(id)
    }

    /** [idempotencyKey]: one UUID per user action, the same on its retries, so a lost answer never adds the songs twice. */
    suspend fun addToPlaylist(id: String, songIds: List<String>, idempotencyKey: String): PlaylistWrite {
        val answer = client.appendToPlaylist(id, songIds, idempotencyKey)
        store.transact { db ->
            val dao = db.index()
            // A feed page at this version or later already holds the appended songs: adding them again would double them.
            // No row: the feed deleted the playlist before a replayed answer came.
            if (dao.playlistRow(id) != null && newer(dao, id, answer)) {
                val last = dao.lastPlaylistPosition(id)
                LibrarySync.putPlaylist(dao, answer, epoch(dao), songIds = null)
                dao.putPlaylistSongs(songIds.mapIndexed { i, songId -> IdxPlaylistSongRow(id, last + 1 + i, songId) })
            }
        }
        requestSync()
        return PlaylistWrite.Done(id)
    }

    suspend fun renamePlaylist(id: String, name: String): PlaylistWrite {
        val version = row(id).version
        return conditional(id, version, applied = { it.str("name") == name }) {
            client.renamePlaylist(id, name, version).also { answer -> keep(id, answer, null) }
        }
    }

    /** Removes the entry at [position] of the visible list (as the playlist page shows it). */
    suspend fun removeFromPlaylist(id: String, position: Int): PlaylistWrite {
        val (row, visible) = store.transact { db -> db.index().playlistRow(id) to db.index().playlistSongIds(id) }
        if (row == null) throw IllegalStateException("playlist not in the index")
        require(position in visible.indices) { "no entry at $position" }
        val stored = SegnoMapping.json.decodeFromString(StoredPlaylist.serializer(), row.json)
        val list = visible.filterIndexed { i, _ -> i != position }
        val body = PlaylistBody(row.name, stored.comment, stored.public, list)
        return conditional(id, row.version, applied = { current -> current.songIdList() == list }) {
            client.replacePlaylist(id, body, row.version).also { answer -> keep(id, answer, list) }
        }
    }

    suspend fun deletePlaylist(id: String): PlaylistWrite {
        val version = row(id).version
        // An own 409 on a delete means the playlist is still there (a replayed delete answers 404): never a success.
        return conditional(id, version, applied = { false }) {
            try {
                client.deletePlaylist(id, version)
            } catch (e: SegnoError.Problem) {
                // A replayed delete whose first try went through: the playlist is gone either way.
                if (e.status != 404) throw e
            }
            store.transact { db -> db.index().deletePlaylist(id); db.index().deletePlaylistSongs(id) }
        }
    }

    private suspend fun row(id: String) = store.transact { it.index().playlistRow(id) } ?: throw IllegalStateException("playlist not in the index")

    /**
     * The answer (or a conflict's `current`) into the index, unless the stored row is already at or above its version (a
     * feed page landed first); [songIds] null keeps the stored list unless the answer carries one.
     */
    private suspend fun keep(id: String, answer: JsonObject, songIds: List<String>?) {
        val list = songIds ?: answer.songIdList()
        store.transact { db -> if (newer(db.index(), id, answer)) LibrarySync.putPlaylist(db.index(), answer, epoch(db.index()), list) }
    }

    /** True when [answer]'s version is above the stored row's (or there is no row, or no version to compare). */
    private suspend fun newer(dao: IndexDao, id: String, answer: JsonObject): Boolean {
        val stored = dao.playlistRow(id)?.version ?: return true
        val version = (answer["version"] as? JsonPrimitive)?.longOrNull ?: return true
        return version > stored
    }

    /**
     * A write with `If-Match: "[version]"`: success, or a `409`/`412` read as §2.8 says. An own `409` at version + 1 is a
     * success only when [applied] finds the change in `current`: a scan bumps the version without changing `updatedBy`
     * (§5.3), so the version rule alone cannot tell a scan from a replay.
     */
    private suspend fun conditional(id: String, version: Long, applied: (JsonObject) -> Boolean, write: suspend () -> Unit): PlaylistWrite {
        try {
            write()
        } catch (e: SegnoError.Problem) {
            val current = e.current
            val conflict = (e.status == 409 && e.code == SegnoError.VERSION_CONFLICT) || e.status == 412
            if (!conflict || current == null) throw e
            keep(id, current, null)
            requestSync()
            val own = (current["updatedBy"] as? JsonObject)?.str("deviceId") == deviceId &&
                (current["version"] as? JsonPrimitive)?.longOrNull == version + 1 && applied(current)
            return if (own) PlaylistWrite.Done(id) else PlaylistWrite.Conflict
        }
        requestSync()
        return PlaylistWrite.Done(id)
    }

    private suspend fun epoch(dao: IndexDao) = dao.syncState()?.epoch ?: 0

    private fun JsonObject.songIdList() = (this["songIds"] as? JsonArray)?.map { it.jsonPrimitive.content }

    @kotlinx.serialization.Serializable
    private class StoredPlaylist(val comment: String? = null, val public: Boolean = false)
}

/** How a playlist write ended (other failures throw). */
sealed interface PlaylistWrite {
    /** The write (or the app's own replayed write) is on the server; [playlistId] is the new id after a create. */
    data class Done(val playlistId: String) : PlaylistWrite
    /** Someone else changed the playlist: the index now holds the server's `current`; nothing was re-applied. */
    data object Conflict : PlaylistWrite
}
