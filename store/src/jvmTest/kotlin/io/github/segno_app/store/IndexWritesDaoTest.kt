package io.github.segno_app.store

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SG-2c (ADR-014 §6): the index reads and writes behind the app's own rating and playlist writes. Synthetic rows. */
class IndexWritesDaoTest {
    private val db = LibraryDatabase.open(Room.inMemoryDatabaseBuilder<LibraryDatabase>(), BundledSQLiteDriver(), Dispatchers.IO)
    private val dao = db.index()

    @After fun close() = db.close()

    private fun album(id: String, rating: Int, playCount: Int, lastPlayedAt: Long?) = IdxAlbumRow(id, "Album $id", "Album $id", "A", "A",
        "Artist", 2001, null, null, null, null, 1, 0, "album $id", 1, rating, 1_000L, playCount, lastPlayedAt, "{}")
    private fun song(id: String) = IdxSongRow(id, "al_1", "Song $id", "Song $id", 1, 1, 100, null, null, "song $id", 1, 0, null, 0, null, "{}")

    @Test fun anAlbumRatingWriteChangesOnlyTheRatingColumn() = runBlocking {
        dao.upsertAlbum(album("al_1", rating = 2, playCount = 7, lastPlayedAt = 42L))
        assertEquals(2, dao.albumRating("al_1"))
        dao.setAlbumRating("al_1", 5)
        assertEquals(5, dao.albumRating("al_1"))
        val row = dao.album("al_1")!!
        assertEquals(5, row.rating)
        assertEquals("the other user-data columns stay", 7, row.playCount)
        assertEquals(42L, row.lastPlayedAt)
        assertNull("an unknown album has no rating", dao.albumRating("al_none"))
        dao.setAlbumRating("al_none", 3) // no row, no error
        assertNull(dao.albumRating("al_none"))
    }

    @Test fun thePlaylistRowCarriesItsVersionAndReadOnly() = runBlocking {
        dao.upsertPlaylist(IdxPlaylistRow("pl_1", "Mix", false, 3, null, 4, null, null, 1, "{}"))
        dao.upsertPlaylist(IdxPlaylistRow("pl_ro", "Shared", true, 1, null, 0, null, null, 1, "{}"))
        assertEquals(3L, dao.playlistRow("pl_1")!!.version)
        assertTrue(dao.playlistRow("pl_ro")!!.readOnly)
        assertNull(dao.playlistRow("pl_none"))
    }

    @Test fun theStoredListKeepsPositionOrderAndDuplicates() = runBlocking {
        listOf("so_1", "so_2", "so_3").forEach { dao.upsertSong(song(it)) }
        dao.upsertPlaylist(IdxPlaylistRow("pl_1", "Mix", false, 3, null, 4, null, null, 1, "{}"))
        // Written out of order: the position decides.
        dao.putPlaylistSongs(listOf(IdxPlaylistSongRow("pl_1", 2, "so_1"), IdxPlaylistSongRow("pl_1", 0, "so_3"),
            IdxPlaylistSongRow("pl_1", 3, "so_3"), IdxPlaylistSongRow("pl_1", 1, "so_2")))
        assertEquals(listOf("so_3", "so_2", "so_1", "so_3"), dao.playlistSongIds("pl_1"))
        assertEquals(emptyList<String>(), dao.playlistSongIds("pl_none"))
    }

    @Test fun albumSongsFollowSegnosOrderWithUnnumberedSongsAfterTheNumbered() = runBlocking {
        // SG-5a: Segno checks §8 `index` against `ORDER BY disc, track IS NULL, track, sort_key, id`.
        fun row(id: String, disc: Int?, track: Int?, title: String) =
            IdxSongRow(id, "al_1", title, title, disc, track, 100, null, null, title, 1, 0, null, 0, null, id)
        listOf(row("so_bonus", 1, null, "A bonus"), row("so_2", 1, 2, "Two"), row("so_1", 1, 1, "One"),
            row("so_d2", 2, 1, "Disc two")).forEach { dao.upsertSong(it) }
        assertEquals(listOf("so_1", "so_2", "so_bonus", "so_d2"), dao.albumSongs("al_1").map { it.json })
    }
}
