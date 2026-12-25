package io.github.segno_app.store

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert

// DB-2: the cover store's index (was the append-only `music/<key>/covers/index` TSV). Cache data like the other
// `cache_*` tables ([LibraryDatabase.CACHE_TABLES]); the cover image files stay files next to it.

/** An album played on this phone: its 472 and 1440 cover copies are wanted. */
@Entity(tableName = "cache_played_albums")
data class PlayedAlbumRow(@PrimaryKey val albumId: String)

@Dao
interface CoverDao {
    @Query("SELECT albumId FROM cache_played_albums") suspend fun played(): List<String>
    @Upsert suspend fun upsertPlayed(rows: List<PlayedAlbumRow>)
}
