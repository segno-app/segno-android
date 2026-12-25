package io.github.segno_app.core.cache

import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.segno.IndexReader
import io.github.segno_app.store.IndexDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * ADR-015 §4: brings the music cache in line with the account's library index (the same `library.db`). Run on IO
 * once when the [cache] opens and after each completed library sync. Evicts the copies of replaced, hidden and removed
 * songs and the rows without a hash (a file the player holds goes when it is released), and rewrites the kept
 * sets' members from the index. Does nothing while the index is not complete.
 *
 * The index is read in one go (under the store's lock, so no sync page lands in between), then applied to the cache under
 * its own lock: a copy is evicted only if it is still the one judged (same `contentHash`), so a download that committed
 * meanwhile stays. During a later snapshot the old index rows stay until its sweep (ADR-014 §2), so nothing is missing
 * before then; a changed hash evicts at once.
 */
class CacheReconcile(
    private val store: LibraryStore,
    private val cache: TrackCache,
    /** Class names and counts only. */
    private val log: (String) -> Unit = {},
) {
    private val mutex = Mutex()

    /** What the index says about one kept set: its members, and its cover when the album or playlist row is there. */
    private class Members(val tracks: List<KeptTrack>, val cover: String?, val coverKnown: Boolean)
    private class Read(val hashes: Map<String, String?>, val members: Map<String, Members>)

    /** One pass. False when it did not run (the index is not complete, or could not be read). */
    suspend fun run(): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            val records = cache.records()
            val sets = cache.addedSets.filter { set -> PREFIXES.any { set.key.startsWith(it) } }
            val read = store.use<Read?>(null) { db ->
                val dao = db.index()
                if (dao.complete() != true) return@use null
                val hashes = HashMap<String, String?>()
                records.map { it.songId }.chunked(CHUNK).forEach { ids -> dao.songHashes(ids).forEach { hashes[it.id] = it.contentHash } }
                val members = HashMap<String, Members>()
                // A set whose rows cannot be read keeps its members this time.
                for (set in sets) runCatching { members(dao, set.key) }.getOrNull()?.let { members[set.key] = it }
                Read(hashes, members)
            } ?: return@withContext false
            // Replaced (another non-null hash), hidden or removed (no row), or without a hash: judged by its hash.
            val stale = records.filter { record ->
                record.contentHash == null || record.songId !in read.hashes ||
                    read.hashes[record.songId].let { it != null && it != record.contentHash }
            }.associate { it.songId to it.contentHash }
            val rewritten = sets.mapNotNull { set ->
                val members = read.members[set.key] ?: return@mapNotNull null
                val cover = if (members.coverKnown) members.cover else set.coverArt
                val next = set.copy(tracks = members.tracks, coverArt = cover)
                next.takeIf { it.tracks != set.tracks || it.coverArt != set.coverArt }
            }
            val evicted = cache.reconcile(stale, rewritten)
            if (evicted > 0 || rewritten.isNotEmpty()) log("Cache reconcile: $evicted evicted, ${rewritten.size} kept sets rewritten")
            true
        }
    }

    private suspend fun members(dao: IndexDao, key: String): Members {
        val id = key.substringAfter('/')
        fun tracks(rows: List<io.github.segno_app.store.IdxObjectRow>) = rows.map { KeptTrack.from(IndexReader.toSong(it)) }
        return when {
            key.startsWith(ALBUM) -> {
                val album = dao.album(id)?.let(IndexReader::toAlbum)
                Members(tracks(dao.albumSongs(id)), album?.coverId, album != null)
            }
            key.startsWith(PLAYLIST) -> {
                val playlist = dao.playlistRow(id)
                Members(tracks(dao.playlistSongs(id)), playlist?.coverId, playlist != null)
            }
            else -> Members(tracks(listOfNotNull(dao.song(id))), null, false)
        }
    }

    private companion object {
        const val ALBUM = "album/"
        const val PLAYLIST = "playlist/"
        /** The kept sets whose membership is the index (ADR-015 §4); `queue/` sets from before DL-1 only expire. */
        val PREFIXES = listOf(ALBUM, PLAYLIST, "track/")
        const val CHUNK = 500
    }
}
