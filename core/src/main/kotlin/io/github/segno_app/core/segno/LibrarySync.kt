package io.github.segno_app.core.segno

import io.github.segno_app.core.library.ArtistFilter
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.store.IdxAlbumArtistRow
import io.github.segno_app.store.IdxAlbumRow
import io.github.segno_app.store.IdxArtistRow
import io.github.segno_app.store.IdxPlaylistRow
import io.github.segno_app.store.IdxPlaylistSongRow
import io.github.segno_app.store.IdxResumeRow
import io.github.segno_app.store.IdxSongArtistRow
import io.github.segno_app.store.IdxSongRow
import io.github.segno_app.store.IdxSyncStateRow
import io.github.segno_app.store.IndexDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.JsonObject

/**
 * ADR-014 §2: keeps `library.db`'s index in step with Segno's change feed (§5.1). One instance per verified
 * session (`LibrarySyncHost`). Triggers go into a conflated channel read by one worker ([launchIn]), so only one run is
 * in flight and a trigger during a run causes exactly one more. Each page is fetched outside a transaction and applied,
 * with the new cursor, phase and ETag, in one [LibraryStore.transact]. A run without a cursor is a snapshot with
 * mark-and-sweep (epoch); `410 cursor_expired` and `{op: reset}` clear the cursor. Name order and letters come with the
 * Album and Artist objects (`sortKey`, `letter`, §4.5/§5.4), so nothing else is fetched for them.
 * BP-CONN-28: the caller's album resume points come as `resume` items (`idx_resume`), Continue Listening's source.
 */
class LibrarySync(
    private val client: SegnoClient,
    private val store: LibraryStore,
    /** `limits.pageSize` from `GET /server` (§3.6), the feed's `limit`. */
    private val pageSize: Int = 500,
) {
    sealed interface Status {
        data object Idle : Status
        /** [firstSnapshot]: no snapshot has completed yet (`idx_sync_state.complete` false). */
        data class Syncing(val firstSnapshot: Boolean) : Status
        data class Failed(val error: Throwable) : Status
    }

    private val mutableStatus = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> get() = mutableStatus
    private val mutableCompleted = MutableStateFlow(0L)
    /** Counts the runs that ended caught up (a StateFlow of [Status] alone can hide a fast Syncing → Idle). */
    val completedRuns: StateFlow<Long> get() = mutableCompleted
    private val triggers = Channel<Unit>(Channel.CONFLATED)
    private val running = Mutex()

    /** Starts the one worker that reads the triggers; cancelling the job stops it (the session ended). */
    fun launchIn(scope: CoroutineScope): Job = scope.launch { for (trigger in triggers) run() }

    /** Asks for a run; conflated, never blocks. */
    fun trigger() { triggers.trySend(Unit) }

    /**
     * One run until `hasMore == false` (or a `304`). Never throws except cancellation: a failure sets [Status.Failed] and
     * returns false; true when the run ended caught up.
     */
    suspend fun run(): Boolean = running.withLock {
        try {
            sync()
            mutableStatus.value = Status.Idle
            mutableCompleted.value++
            true
        } catch (e: CancellationException) {
            mutableStatus.value = Status.Idle
            throw e
        } catch (e: Exception) {
            mutableStatus.value = Status.Failed(e)
            false
        }
    }

    private suspend fun sync() {
        var state = store.transact { it.index().syncState() } ?: EMPTY
        mutableStatus.value = Status.Syncing(firstSnapshot = !state.complete)
        var applied = false
        while (true) {
            val cursor = state.cursor
            // Only a caught-up `changes` cursor carries its ETag (the head cursor, §5.1 "Empty").
            val answer = try {
                client.changes(cursor, pageSize, ifNoneMatch = state.etag.takeIf { cursor != null && state.phase == CHANGES })
            } catch (e: SegnoError.Problem) {
                // A 410 to a cursor-less request cannot be cured by starting over: fail until the next trigger.
                if (e.status != 410 || cursor == null) throw e
                state = store.transact { db -> forgetCursor(db.index()) }
                continue
            }
            val page = when (answer) {
                FeedAnswer.NotModified -> break
                is FeedAnswer.Page -> answer
            }
            if (cursor == null && page.page.changes.any { it.op == RESET }) throw IllegalStateException("reset in a new snapshot")
            // Segno answers its own cursor when nothing is newer: nothing to write, no `GET /library`.
            if (page.page.changes.isEmpty() && page.page.cursor == cursor && page.page.phase == state.phase) break
            state = store.transact { db -> apply(db.index(), page.page, page.etag, snapshotStart = cursor == null) }
            applied = true
            if (state.cursor != null && !page.page.hasMore) break
        }
        if (applied) {
            val generation = client.library().generation
            if (generation != state.generation) store.transact { db ->
                db.index().syncState()?.let { db.index().putSyncState(it.copy(generation = generation)) }
            }
        }
    }

    /** `410`: the next request starts a new snapshot; the index stays visible until that snapshot's sweep. */
    private suspend fun forgetCursor(dao: IndexDao): IdxSyncStateRow =
        (dao.syncState() ?: EMPTY).copy(cursor = null, phase = null, etag = null).also { dao.putSyncState(it) }

    /** One page in the caller's transaction. Returns the new feed position (cursor null after a `reset`). */
    private suspend fun apply(dao: IndexDao, page: FeedPage, etag: String?, snapshotStart: Boolean): IdxSyncStateRow {
        val old = dao.syncState() ?: EMPTY
        // S3: the first page of a snapshot bumps the epoch; every upsert stamps its row with it.
        val epoch = if (snapshotStart) old.epoch + 1 else old.epoch
        val inSnapshot = snapshotStart || old.phase == SNAPSHOT
        // The sweep's epoch is the car's refresh mark (ADR-014 §5).
        var swept = old.sweptEpoch
        // The first `changes` page ends the snapshot: sweep before its ops (they belong to the new index).
        if (inSnapshot && page.phase == CHANGES) { sweep(dao, epoch); swept = epoch }
        for (change in page.changes) {
            if (change.op == RESET) {
                // S2: the rest of the page and its cursor are discarded; the next request starts a new snapshot.
                return old.copy(cursor = null, phase = null, etag = null, epoch = epoch).also { dao.putSyncState(it) }
            }
            applyChange(dao, change, epoch, changesPage = page.phase == CHANGES)
        }
        if (inSnapshot && page.phase == SNAPSHOT && !page.hasMore) { sweep(dao, epoch); swept = epoch }
        // §5.1: the index is exact only at `changes` with `hasMore == false`; the sweep alone does not complete it.
        val caughtUp = page.phase == CHANGES && !page.hasMore
        return old.copy(cursor = page.cursor, phase = page.phase, etag = etag.takeIf { caughtUp },
            epoch = epoch, complete = old.complete || caughtUp, sweptEpoch = swept).also { dao.putSyncState(it) }
    }

    /** Rows the snapshot did not write go all at once, with the join rows they own. */
    private suspend fun sweep(dao: IndexDao, epoch: Long) {
        dao.sweepArtists(epoch)
        dao.sweepAlbums(epoch)
        dao.sweepSongs(epoch)
        dao.sweepPlaylists(epoch)
        dao.sweepResume(epoch)
        dao.sweepAlbumArtists()
        dao.sweepSongArtists()
        dao.sweepPlaylistSongs()
        dao.sweepArtistAlbums()
    }

    private suspend fun applyChange(dao: IndexDao, change: FeedChange, epoch: Long, changesPage: Boolean) {
        when (change.op) {
            UPSERT -> upsert(dao, change, epoch, changesPage)
            DELETE -> delete(dao, change.type, change.id ?: return)
            else -> Unit // §2.6: unknown ops are skipped.
        }
    }

    private suspend fun upsert(dao: IndexDao, change: FeedChange, epoch: Long, changesPage: Boolean) {
        val data = change.data ?: return
        val json = data.toString()
        when (change.type) {
            "artist" -> {
                val a = decode(SegnoArtist.serializer(), data)
                dao.upsertArtist(IdxArtistRow(a.id, a.name, a.sortName ?: a.name, a.sortKey, a.letter, ArtistFilter.fold(a.name),
                    a.cover?.id, a.accent?.toString(), epoch, a.userRating, epochMs(a.starredAt), a.playCount, epochMs(a.lastPlayedAt), json,
                    a.albumCount, epochMs(a.lastStartedAt)))
            }
            "album" -> {
                val a = decode(SegnoAlbum.serializer(), data)
                dao.upsertAlbum(IdxAlbumRow(a.id, a.name, a.sortName ?: a.name, a.sortKey, a.letter, a.artistName, a.year,
                    releaseKey(a.releaseDate), epochMs(a.createdAt), a.cover?.id, a.accent?.toString(), a.songCount, a.durationMs,
                    ArtistFilter.fold("${a.name} ${a.artistName}"), epoch, a.userRating, epochMs(a.starredAt), a.playCount,
                    epochMs(a.lastPlayedAt), json, a.originalReleaseDate?.year ?: a.releaseDate?.year ?: a.year,
                    a.credit?.toString(), epochMs(a.lastStartedAt), a.releaseKey))
                // S1: the album owns its album_artists rows.
                dao.deleteAlbumArtists(a.id)
                dao.putAlbumArtists(a.artists.mapIndexed { i, ref -> IdxAlbumArtistRow(a.id, ref.id, i) })
            }
            "song" -> {
                val s = decode(SegnoSong.serializer(), data)
                val albumId = s.albumId ?: throw SegnoError.Decoding() // the index needs the song's album
                dao.upsertSong(IdxSongRow(s.id, albumId, s.title, s.sortTitle ?: s.title, s.disc, s.track, s.durationMs, s.cover?.id,
                    s.file?.contentHash, ArtistFilter.fold("${s.title} ${s.artistName.orEmpty()} ${s.albumName.orEmpty()}"), epoch,
                    s.userRating, epochMs(s.starredAt), s.playCount, epochMs(s.lastPlayedAt), json))
                dao.deleteSongArtists(s.id)
                dao.putSongArtists(s.artists.map { it.id }.distinct().map { IdxSongArtistRow(s.id, it) })
            }
            "playlist" -> putPlaylist(dao, data, epoch, songIds = decode(SegnoPlaylist.serializer(), data).songIds)
            "userdata" -> {
                // Only the user-data columns (an album's and an artist's last start too); an unknown id changes nothing (its
                // user data comes with its upsert).
                val id = change.id ?: return
                val u = decode(FeedUserData.serializer(), data)
                val target = id.substringAfter(':')
                when (id.substringBefore(':')) {
                    "song" -> dao.songUserData(target, u.rating, epochMs(u.starredAt), u.playCount, epochMs(u.lastPlayedAt))
                    "album" -> dao.albumUserData(target, u.rating, epochMs(u.starredAt), u.playCount, epochMs(u.lastPlayedAt), epochMs(u.lastStartedAt))
                    "artist" -> dao.artistUserData(target, u.rating, epochMs(u.starredAt), u.playCount, epochMs(u.lastPlayedAt), epochMs(u.lastStartedAt))
                }
            }
            // BP-CONN-28 (§5.1): an album resume point, id `album:<albumId>`; playlist points are not in the feed.
            "resume" -> {
                val albumId = albumOfResume(change.id) ?: return
                val row = resumeRow(albumId, decode(ResumePoint.serializer(), data), epoch)
                // A `changes` page fetched before a live `resume.updated` landed must not move the
                // point back; the snapshot (a new epoch) still writes every point as Segno has it.
                val stored = if (changesPage) dao.resume(albumId)?.takeIf { it.epoch == epoch }?.updatedAt else null
                val at = row.updatedAt
                if (stored != null && (at == null || at < stored)) return
                dao.upsertResume(row)
            }
            else -> Unit // §2.6: unknown types are skipped.
        }
    }

    /** A delete removes the row and only the join rows it owns; an unknown id is a no-op. */
    private suspend fun delete(dao: IndexDao, type: String?, id: String) {
        when (type) {
            // S1: an artist owns no join rows (readers JOIN idx_artists), so an artist that comes back keeps its albums.
            "artist" -> dao.deleteArtist(id)
            "album" -> { dao.deleteAlbum(id); dao.deleteAlbumArtists(id) } // its songs go by their own deletes
            "song" -> { dao.deleteSong(id); dao.deleteSongArtists(id) }
            "playlist" -> { dao.deletePlaylist(id); dao.deletePlaylistSongs(id) }
            "resume" -> albumOfResume(id)?.let { dao.deleteResume(it) }
        }
    }

    internal companion object {
        const val SNAPSHOT = "snapshot"
        const val CHANGES = "changes"
        const val UPSERT = "upsert"
        const val DELETE = "delete"
        const val RESET = "reset"
        val EMPTY = IdxSyncStateRow(cursor = null, phase = null, etag = null, epoch = 0, complete = false, generation = null)

        fun <T> decode(strategy: DeserializationStrategy<T>, data: JsonObject): T = try {
            SegnoMapping.json.decodeFromJsonElement(strategy, data)
        } catch (_: IllegalArgumentException) {
            throw SegnoError.Decoding() // SerializationException is one; the page rolls back and the run fails
        }

        /** `releaseDate` as yyyymmdd, a missing month or day as 0 (ADR-014 §1); null without a year. */
        fun releaseKey(date: DateParts?): Int? = date?.year?.let { it * 10_000 + (date.month ?: 0) * 100 + (date.day ?: 0) }

        /**
         * A §4.5 playlist object into `idx_playlists` (the object as its `json`). [songIds] replaces the stored list
         * (`idx_playlist_songs`); null keeps it (the write answers carry no `songIds`).
         */
        suspend fun putPlaylist(dao: IndexDao, data: JsonObject, epoch: Long, songIds: List<String>?) {
            val p = decode(SegnoPlaylist.serializer(), data)
            dao.upsertPlaylist(IdxPlaylistRow(p.id, p.name, p.readOnly, p.version, epochMs(p.updatedAt), p.songCount, p.cover?.id,
                p.accent?.toString(), epoch, data.toString()))
            if (songIds == null) return
            dao.deletePlaylistSongs(p.id)
            dao.putPlaylistSongs(songIds.mapIndexed { i, songId -> IdxPlaylistSongRow(p.id, i, songId) })
        }

        /** The album of a feed resume id (`album:<albumId>`); null for another kind. */
        private fun albumOfResume(id: String?): String? = id?.takeIf { it.startsWith("album:") }?.removePrefix("album:")

        /** A §8 point (the feed's or `resume.updated`'s) as its `idx_resume` row, stamped with [epoch]. */
        fun resumeRow(albumId: String, p: ResumePoint, epoch: Long) =
            IdxResumeRow(albumId, p.songId, p.index, p.positionMs, p.songDurationMs, epochMs(p.updatedAt), epoch)
    }
}
