package io.github.segno_app.core.segno

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.segno_app.core.accent.AccentKind
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.album
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.artist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.page
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.playlist
import io.github.segno_app.store.LibraryDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * §6.7 accents and §4.5 Artist `genres`: the index is filled the real way ([LibrarySync] from a scripted
 * feed of contract-shaped objects) and read through [IndexReader]. Synthetic ids, names and colours only.
 *
 * - al_1 (cv_1): accent red (FakeSegnoFeed's `accentJson`, `raw` #C84A52); al_2 (cv_2): `accent: null`
 * - al_3 (cv_3, red) and pl_3 (cv_3, green): the same cover on an album and a playlist
 * - al_4 (cv_4): an accent whose `coverId` is cv_other
 * - pl_1 (cv_p1): green; ar_1 (cv_ar1): blue; ar_jazz `genres: ["Jazz", "Soul"]`, ar_none `genres: []`
 */
class IndexAccentTest {
    @get:Rule val tmp = TemporaryFolder()
    private val fake = FakeSegnoFeed()
    private lateinit var store: LibraryStore
    private lateinit var reader: IndexReader

    @After fun close() {
        if (::store.isInitialized) store.close()
        fake.close()
    }

    private fun build(path: String): LibraryDatabase =
        LibraryDatabase.open(Room.databaseBuilder<LibraryDatabase>(path), BundledSQLiteDriver(), Dispatchers.IO)

    private fun cover(id: String) =
        """{"id":"$id","etag":"\"e-$id\"","sizes":[64,288,472,1024,1440],"original":{"width":1400,"height":1400}}"""
    private val green = "#339A4D"
    private val blue = "#1A33B3"

    private fun playlistWith(id: String, coverId: String, rgb: String) = playlist(id, emptyList())
        .replace(""""cover":null,"accent":null""", """"cover":${cover(coverId)},"accent":${FakeSegnoFeed.palette(coverId, rgb)}""")
    private fun artistWith(id: String, coverId: String, rgb: String) = artist(id)
        .replace(""""accent":null,"cover":null""", """"accent":${FakeSegnoFeed.palette(coverId, rgb)},"cover":${cover(coverId)}""")
    private fun artistGenres(id: String, genres: String) = artist(id).replace(""""genres":[]""", """"genres":$genres""")

    private fun synced() = runBlocking {
        fake.pages[""] = { page("snapshot", "c_1", false,
            artist("ar_1x"), artistWith("ar_1", "cv_ar1", blue),
            artistGenres("ar_jazz", """["Jazz","Soul"]"""), artistGenres("ar_none", "[]"),
            album("al_1", artists = listOf("ar_1x")), album("al_2", artists = listOf("ar_1x"), accent = false),
            album("al_3", artists = listOf("ar_1x")),
            album("al_4", artists = listOf("ar_1x")).replace(""""coverId":"cv_al_4"""", """"coverId":"cv_other""""),
            album("al_jazz", artists = listOf("ar_jazz")), album("al_none", artists = listOf("ar_none")),
            playlistWith("pl_1", "cv_p1", green), playlistWith("pl_3", "cv_al_3", green)) }
        store = LibraryStore(File(tmp.root, "library.db"), ::build)
        reader = IndexReader(store)
        assertTrue("the sync ends caught up", LibrarySync(fake.client(), store, 500).run())
    }

    @Test(timeout = 20_000) fun anAlbumCoverGetsTheAlbumsAccent() = runBlocking {
        synced()
        val accent = reader.accent("cv_al_1")!!
        assertEquals(AccentKind.chromatic, accent.kind)
        assertEquals("#C84A52", accent.raw.hex)
        assertEquals("#EC928B", accent.text.hex)
    }

    /** An album whose `accent` is null has no accent in the index (→ the fallback, not a local colour). */
    @Test(timeout = 20_000) fun anAlbumWithAccentNullHasNone() = runBlocking {
        synced()
        assertNull(reader.accent("cv_al_2"))
    }

    @Test(timeout = 20_000) fun aPlaylistOrArtistCoverGetsItsAccent() = runBlocking {
        synced()
        assertEquals(green, reader.accent("cv_p1")?.raw?.hex)
        assertEquals(blue, reader.accent("cv_ar1")?.raw?.hex)
    }

    @Test(timeout = 20_000) fun theAlbumRowWinsOverAPlaylistWithTheSameCover() = runBlocking {
        synced()
        assertEquals("#C84A52", reader.accent("cv_al_3")?.raw?.hex)
    }

    @Test(timeout = 20_000) fun anUnknownCoverOrAnAccentOfAnotherCoverHasNone() = runBlocking {
        synced()
        assertNull(reader.accent("cv_unknown"))
        assertNull("the accent names cv_other, not the album's cover", reader.accent("cv_al_4"))
    }

    /** C.1: the artist page's genre is Segno's first `genres` entry; none with `[]`. Green pin (already mapped). */
    @Test(timeout = 20_000) fun theArtistPageGenreIsSegnosFirstGenre() = runBlocking {
        synced()
        assertEquals("Jazz", reader.artist("ar_jazz").first()!!.artist.genre)
        assertNull(reader.artist("ar_none").first()!!.artist.genre)
    }
}
