package io.github.segno_app.store

import androidx.room.ConstructedBy
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor
import androidx.sqlite.SQLiteDriver
import kotlin.coroutines.CoroutineContext

/**
 * OF-1 `library.db`, one file per account. DB-1: it is durable. It holds the music cache's index ([CACHE_TABLES]), which
 * is authoritative, beside the Segno library index ([INDEX_TABLES]), which can be cleared and fetched again. There is
 * no destructive fallback. Every schema change bumps [VERSION] with a real migration (passed to [open]) and a test, and
 * the exported schema of each version is in `store/schemas/`. Recreating the whole file stays only the
 * last resort for a damaged file (`LibraryStore`): without the cache's state row it reads as "no index", and the cache
 * then adopts the audio it finds instead of deleting it.
 */
@Database(
    entities = [
        CacheStateRow::class, CacheTrackRow::class, CacheSetRow::class, CachePendingRow::class, CacheLegacyRow::class,
        CacheCancelledRow::class, WaveformRow::class,
        PlayedAlbumRow::class,
        // SG-2a (ADR-014 §1): the Segno library index.
        IdxArtistRow::class, IdxAlbumRow::class, IdxSongRow::class, IdxPlaylistRow::class, IdxAlbumArtistRow::class,
        IdxSongArtistRow::class, IdxPlaylistSongRow::class, IdxArtistAlbumRow::class, IdxSyncStateRow::class,
        // BP-CONN-28: the caller's album resume points.
        IdxResumeRow::class,
        IdxAlbumFts::class, IdxSongFts::class, IdxArtistFts::class,
    ],
    version = LibraryDatabase.VERSION,
    exportSchema = true,
)
@ConstructedBy(LibraryDatabaseConstructor::class)
abstract class LibraryDatabase : RoomDatabase() {
    abstract fun cache(): CacheDao
    abstract fun waveforms(): WaveformDao
    abstract fun covers(): CoverDao
    abstract fun index(): IndexDao

    companion object {
        const val VERSION = 8

        /**
         * SG-2a: the Segno library index, refetchable from the change feed: a migration may clear these, and they fill
         * again from the server (clearing `idx_sync_state` with the rest makes the next sync a new snapshot).
         */
        val INDEX_TABLES: List<String> get() = listOf("idx_artists", "idx_albums", "idx_songs", "idx_playlists",
            "idx_album_artists", "idx_song_artists", "idx_playlist_songs", "idx_artist_albums", "idx_sync_state",
            "idx_resume", "idx_albums_fts", "idx_songs_fts", "idx_artists_fts")

        /**
         * The music cache's index: never dropped or cleared by a migration (the music on the phone depends on it). DB-3:
         * also `waveforms`, which could be computed again but is no catalogue data, so a catalogue rebuild keeps it.
         */
        val CACHE_TABLES = listOf("cache_state", "cache_tracks", "cache_sets", "cache_pending", "cache_legacy",
            "cache_replacements_cancelled", "waveforms", "cache_played_albums")

        /** Finishes a platform builder: AndroidSQLiteDriver on the phone, BundledSQLiteDriver in JVM tests. */
        fun open(builder: Builder<LibraryDatabase>, driver: SQLiteDriver, queryContext: CoroutineContext): LibraryDatabase =
            builder.setDriver(driver).setQueryCoroutineContext(queryContext).build()
    }
}

// Room's KSP processor generates the actual object for each target.
@Suppress("KotlinNoActualForExpect")
expect object LibraryDatabaseConstructor : RoomDatabaseConstructor<LibraryDatabase> {
    override fun initialize(): LibraryDatabase
}
