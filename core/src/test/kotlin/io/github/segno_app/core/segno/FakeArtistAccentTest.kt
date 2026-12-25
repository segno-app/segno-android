package io.github.segno_app.core.segno

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.testing.FakeSegnoServer
import io.github.segno_app.store.LibraryDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The fake server's artist `genres` and `accent` reach the index the real way (sign-in,
 * [LibrarySync]), and the artist's cover finds that accent's palette ([IndexReader.accent], what the artist page asks the
 * accent resolver for). Synthetic data only.
 */
class FakeArtistAccentTest {
    @get:Rule val tmp = TemporaryFolder()
    /** The fake's one artist (`FakeSegnoApi.ARTIST_ID`). */
    private val ARTIST = "artist-1"

    private fun build(path: String): LibraryDatabase =
        LibraryDatabase.open(Room.databaseBuilder<LibraryDatabase>(path), BundledSQLiteDriver(), Dispatchers.IO)

    @Test(timeout = 30_000) fun theArtistsPaletteComesFromItsSegnoAccent() = runBlocking {
        FakeSegnoServer().use { server ->
            server.segnoMedia.artistGenres = mapOf(ARTIST to listOf("Jazz", "Soul"))
            server.segnoMedia.artistAccents = mapOf(ARTIST to "#3A7BD5")
            val http = OkHttpClient()
            val device = DeviceInfo(id = "0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")
            val token = SegnoClient(server.baseUrl, null, http).login("synthetic", "synthetic-password", device).token
            val store = LibraryStore(File(tmp.root, "library.db"), ::build)
            try {
                assertEquals(true, LibrarySync(SegnoClient(server.baseUrl, token, http), store, 500).run())
                val reader = IndexReader(store)
                val artist = reader.artist(ARTIST).first()!!.artist
                assertEquals("Jazz", artist.genre)
                assertEquals("cv_${ARTIST}", artist.coverArt)
                val accent = assertNotNullAnd(reader.accent(artist.coverArt!!))
                assertEquals("#3A7BD5", accent.raw.hex)
                assertEquals("#3A7BD5", accent.text.hex)
            } finally { store.close() }
        }
    }

    private fun <T : Any> assertNotNullAnd(value: T?): T { assertNotNull("the artist's accent is in the index", value); return value!! }
}
