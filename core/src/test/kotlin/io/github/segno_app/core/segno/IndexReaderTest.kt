package io.github.segno_app.core.segno

import androidx.room.Room
import androidx.room.useWriterConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.segno_app.core.library.LibrarySection
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.delete
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.page
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.resume
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.userdata
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.AlbumProgress
import io.github.segno_app.core.model.AlbumResume
import io.github.segno_app.core.model.Artist
import io.github.segno_app.core.model.ArtistReference
import io.github.segno_app.core.model.CreditPiece
import io.github.segno_app.store.LibraryDatabase
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-014 §4: the screens' reads from the index. The index is filled the real way, by
 * [LibrarySync] from a scripted feed of contract-shaped objects (§4.5, §5.1), then read through [IndexReader].
 * Synthetic ids and names only.
 *
 * The library (sortKey → name order: al_4 "#01", al_2 "A01", al_1 "B01", al_3 "C01", al_5 "C01" (tie, by id)):
 * - al_1 "Bravo" (ar_a): added 01-05, released 2001-03, played 11-10 10:00, 5 plays, rating 4, cv_1; so_11 (ar_a, ar_b),
 *   so_12, so_13 (disc 2), so_14 (hidden by a `delete` in the changes page)
 * - al_2 "alpha" (ar_a): added 01-03, released 2010 (year only), never played, cv_2; so_21
 * - al_3 "Charlie" (ar_b): added 01-07, released 1999-12-31, played 11-12, 5 plays, rating 4, no cover; so_31 (ar_b, ar_g), so_32
 * - al_4 "1984" (ar_b, ar_0): added 01-05, released 2010-01, played 11-10 10:00, 2 plays, rating 5, cv_4; so_41
 * - al_5 "Charlie Two" (ar_a): added 01-01, no release date, no year, never played, cv_5; so_51
 * - pl_1 "Mix" = so_32, so_14, so_11, so_32 (cv_p1); pl_2 "Another" = empty, no cover
 * - artists ar_0 "!!!" (#), ar_a "Alpha Band" (A), ar_b "Beta" (B): album artists; ar_g "Guest" (G): only on so_31.
 */
class IndexReaderTest {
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

    private fun open() {
        store = LibraryStore(File(tmp.root, "library.db"), ::build)
        reader = IndexReader(store)
    }

    private suspend fun synced() {
        scriptLibrary()
        open()
        assertTrue("the sync ends caught up", LibrarySync(fake.client(), store, 500).run())
    }

    private suspend fun exec(sql: String, vararg args: Any) {
        var failure: Throwable? = null
        store.use(Unit) { db ->
            try {
                db.useWriterConnection { connection ->
                    connection.usePrepared(sql) { s ->
                        args.forEachIndexed { i, v ->
                            when (v) {
                                is String -> s.bindText(i + 1, v)
                                is Number -> s.bindLong(i + 1, v.toLong())
                                else -> error("bind $v")
                            }
                        }
                        s.step()
                    }
                }
            } catch (e: Exception) { failure = e }
        }
        failure?.let { throw AssertionError("index write failed: $sql", it) }
    }

    private fun ids(albums: List<Album>) = albums.map { it.id }

    // ---- the synthetic library (§4.5 shapes) ----

    private val names = mapOf("ar_0" to "!!!", "ar_a" to "Alpha Band", "ar_b" to "Beta", "ar_g" to "Guest")
    private fun refs(ids: List<String>) = ids.joinToString(",") { """{"id":"$it","name":"${names[it]}"}""" }
    private fun credit(ids: List<String>) = ids.joinToString(""",{"text":" & "},""") { """{"text":"${names[it]}","artistId":"$it"}""" }
    private fun cover(id: String?) = if (id == null) "null" else
        """{"id":"$id","etag":"\"e-$id\"","sizes":[64,288,472,1024,1440],"original":{"width":1400,"height":1400}}"""
    private fun up(type: String, id: String, data: String) = """{"op":"upsert","type":"$type","id":"$id","data":$data}"""
    private fun time(value: String?) = value?.let { "\"$it\"" } ?: "null"

    private fun artist(id: String, sortKey: String, albumCount: Int, coverId: String? = null) = up("artist", id,
        """{"id":"$id","name":"${names[id]}","sortName":"${names[id]}","sortKey":"$sortKey","letter":"${sortKey.take(1)}",
           "genres":[],"albumCount":$albumCount,"songCount":1,"accent":null,"cover":${cover(coverId)},"userRating":0,
           "starredAt":null,"playCount":0,"lastPlayedAt":null,"updatedAt":"2026-11-01T00:00:00.000Z"}""")

    private fun album(
        id: String, name: String, sortKey: String, artists: List<String>, createdAt: String, releaseDate: String, year: Int?,
        lastPlayedAt: String?, playCount: Int, rating: Int, coverId: String?, songCount: Int, lastStartedAt: String? = null,
        releaseKey: String? = null, originalReleaseDate: String = "null",
    ) = up("album", id,
        """{"id":"$id","name":"$name","sortName":"$name","sortKey":"$sortKey","letter":"${sortKey.take(1)}","libraryId":"lib_1",
           "artistName":"${artists.joinToString(" & ") { names[it]!! }}","artists":[${refs(artists)}],"isCompilation":false,
           "year":${year ?: "null"},"releaseDate":$releaseDate,"originalReleaseDate":$originalReleaseDate,"genres":[],"releaseTypes":["album"],
           "tags":[],"recordLabel":null,"catalogNumber":null,"songCount":$songCount,"durationMs":${songCount * 180_000},
           "discs":[{"disc":1,"title":null,"songCount":$songCount,"durationMs":${songCount * 180_000}}],"replayGain":null,
           "cover":${cover(coverId)},"accent":null,"waveformsReady":0,"sizeBytes":1000,"createdAt":"$createdAt",
           "updatedAt":"$createdAt","userRating":$rating,"starredAt":null,"playCount":$playCount,
           "lastPlayedAt":${time(lastPlayedAt)},"lastStartedAt":${time(lastStartedAt)},"credit":[${credit(artists)}]
           ${releaseKey?.let { ""","releaseKey":"$it"""" }.orEmpty()}}""")

    private fun song(id: String, albumId: String, disc: Int, track: Int, artists: List<String>, coverId: String?) = up("song", id,
        """{"id":"$id","title":"Song $id","sortTitle":"Song $id","albumId":"$albumId","albumName":"Album $albumId",
           "artistName":"${artists.joinToString(" & ") { names[it]!! }}","artists":[${refs(artists)}],
           "albumArtistName":"${names[artists.first()]}","albumArtists":[${refs(artists.take(1))}],"track":$track,"disc":$disc,
           "discSubtitle":null,"durationMs":180000,"sampleCount":null,"year":2001,"genres":[],"tags":[],
           "file":{"suffix":"flac","contentType":"audio/flac","codec":"flac","bitRate":900000,"bitDepth":16,"sampleRate":44100,
                   "channels":2,"sizeBytes":1000,"contentHash":"hash-$id"},
           "replayGain":{"trackGainDb":null,"trackPeak":null,"albumGainDb":null,"albumPeak":null},"cover":${cover(coverId)},
           "waveform":null,"createdAt":"2026-01-02T03:04:05.000Z","updatedAt":"2026-01-02T03:04:05.000Z","userRating":0,
           "starredAt":null,"playCount":0,"lastPlayedAt":null,"credit":[${credit(artists)}]}""")

    private fun playlist(id: String, name: String, songIds: List<String>, songCount: Int, coverId: String?) = up("playlist", id,
        """{"id":"$id","name":"$name","comment":null,"owner":{"id":"u_1","name":"synthetic"},"public":false,"readOnly":false,
           "songCount":$songCount,"durationMs":${songCount * 180_000},"cover":${cover(coverId)},"accent":null,"version":1,
           "createdAt":"2026-01-02T03:04:05.000Z","updatedAt":"2026-01-02T03:04:05.000Z","updatedBy":null,
           "songIds":[${songIds.joinToString(",") { "\"$it\"" }}]}""")

    /** Snapshot (two pages), then a changes page that hides so_14; caught up at c_3. */
    private fun scriptLibrary() {
        fake.pages[""] = { page("snapshot", "c_1", true,
            artist("ar_0", "#21", 1), artist("ar_a", "A616c", 3, coverId = "cv_ar_a"), artist("ar_b", "B62", 2), artist("ar_g", "G67", 0),
            album("al_1", "Bravo", "B01", listOf("ar_a"), "2026-01-05T00:00:00.000Z", """{"year":2001,"month":3}""", 2001,
                "2026-11-10T10:00:00.000Z", 5, 4, "cv_1", 3, lastStartedAt = "2026-11-09T10:00:00.000Z", releaseKey = "8a"),
            album("al_2", "alpha", "A01", listOf("ar_a"), "2026-01-03T00:00:00.000Z", """{"year":2010}""", 2010, null, 0, 0, "cv_2", 1, releaseKey = "7f"),
            album("al_3", "Charlie", "C01", listOf("ar_b"), "2026-01-07T00:00:00.000Z", """{"year":1999,"month":12,"day":31}""", 1999,
                "2026-11-12T10:00:00.000Z", 5, 4, null, 2, lastStartedAt = "2026-11-11T10:00:00.000Z", releaseKey = "8a"),
            album("al_4", "1984", "#01", listOf("ar_b", "ar_0"), "2026-01-05T00:00:00.000Z", """{"year":2010,"month":1}""", 2010,
                "2026-11-10T10:00:00.000Z", 2, 5, "cv_4", 1, releaseKey = "7f3a"),
            album("al_5", "Charlie Two", "C01", listOf("ar_a"), "2026-01-01T00:00:00.000Z", "null", null, null, 0, 0, "cv_5", 1, releaseKey = "ff")) }
        fake.pages["c_1"] = { page("snapshot", "c_2", true,
            song("so_13", "al_1", 2, 1, listOf("ar_a"), "cv_1"), song("so_12", "al_1", 1, 2, listOf("ar_a"), "cv_1"),
            song("so_11", "al_1", 1, 1, listOf("ar_a", "ar_b"), "cv_1"), song("so_14", "al_1", 1, 3, listOf("ar_a"), "cv_1"),
            song("so_21", "al_2", 1, 1, listOf("ar_a"), "cv_2"),
            song("so_31", "al_3", 1, 1, listOf("ar_b", "ar_g"), null), song("so_32", "al_3", 1, 2, listOf("ar_b"), null),
            song("so_41", "al_4", 1, 1, listOf("ar_b", "ar_0"), "cv_4"), song("so_51", "al_5", 1, 1, listOf("ar_a"), "cv_5"),
            playlist("pl_1", "Mix", listOf("so_32", "so_14", "so_11", "so_32"), 3, "cv_p1"),
            playlist("pl_2", "Another", emptyList(), 0, null)) }
        fake.pages["c_2"] = { page("changes", "c_3", false, delete("song", "so_14")) }
        fake.counts = """{"artists":4,"albums":5,"songs":8,"playlists":2}"""
    }

    // ---- the first loading state ----

    @Test(timeout = 20_000) fun theLoadingStateEndsOnlyWhenTheSnapshotHasCompleted() = runBlocking {
        open()
        assertFalse("an empty index is still loading", reader.complete.first())
        // The snapshot's first page lands, the second fails: rows are there, but the index is not complete.
        scriptLibrary()
        val second = fake.pages.remove("c_1")!!
        assertFalse(LibrarySync(fake.client(), store, 500).run())
        assertFalse(reader.complete.first())
        fake.pages["c_1"] = second
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        assertTrue(withTimeout(5_000) { reader.complete.first { it } })
    }

    // ---- the Albums tab ----

    @Test(timeout = 20_000) fun nameOrderIsSortKeyThenIdWithLetterSections() = runBlocking {
        synced()
        assertEquals(listOf("al_4", "al_2", "al_1", "al_3", "al_5"), ids(reader.albums(IndexSort.NAME).first()))
        assertEquals(listOf(LibrarySection("#", 1, 0), LibrarySection("A", 1, 1), LibrarySection("B", 1, 2), LibrarySection("C", 2, 3)),
            reader.albumList(IndexSort.NAME).first().runs)
        assertTrue("other sorts have no letter runs", reader.albumList(IndexSort.ADDED).first().runs.isEmpty())
    }

    /** Now Playing's header reads the playing album's tile (release types, year, length) from the index; an unknown album has none. */
    @Test(timeout = 20_000) fun albumTileComesFromTheIndexedAlbum() = runBlocking {
        synced()
        assertEquals(listOf("album"), reader.albumTile("al_1")?.releaseTypes)
        assertNull(reader.albumTile("al_missing"))
    }

    @Test(timeout = 20_000) fun everyColumnSortBreaksTiesBySortKeyThenId() = runBlocking {
        synced()
        suspend fun order(sort: IndexSort) = ids(reader.albums(sort).first())
        assertEquals("added desc; al_4 and al_1 tie", listOf("al_3", "al_4", "al_1", "al_2", "al_5"), order(IndexSort.ADDED))
        assertEquals("released desc (missing month 0); no date last", listOf("al_4", "al_2", "al_1", "al_3", "al_5"), order(IndexSort.RELEASED))
        assertEquals("started albums only, the last start first; al_4 was played, never started", listOf("al_3", "al_1"), order(IndexSort.RECENT))
    }

    // ---- Artists, Playlists, Home ----

    @Test(timeout = 20_000) fun theArtistsTabListsAlbumArtistsOnlyByNameWithLetters() = runBlocking {
        synced()
        assertEquals("ar_g is only a track artist", listOf("ar_0", "ar_a", "ar_b"), reader.artists().first().map { it.id })
        assertEquals(listOf(LibrarySection("#", 1, 0), LibrarySection("A", 1, 1), LibrarySection("B", 1, 2)), reader.artistList().first().runs)
    }

    @Test(timeout = 20_000) fun homeHasItsShelvesWithRecentlyPlayedByTheLastStart() = runBlocking {
        synced()
        val home = reader.home().first()
        assertEquals(listOf("al_3", "al_4", "al_1", "al_2", "al_5"), ids(home.recentlyAdded))
        assertEquals("BP-CONN-28: album starts", listOf("al_3", "al_1"), ids(home.recentlyPlayed))
        assertEquals("carrying the start as played", "2026-11-11T10:00:00Z", home.recentlyPlayed.first().played)
        assertTrue("no point, no progress (finished is never inferred)", home.recentlyPlayed.all { it.progress == null && it.resume == null })
        assertEquals("N-1: plays for the Artists faces (al_4 played, never started)", listOf("al_3", "al_4", "al_1"), ids(home.played))
        assertTrue("no points yet", home.continueListening.isEmpty())
        assertEquals(listOf("pl_2", "pl_1"), home.playlists.map { it.id })
        assertEquals(listOf("pl_2", "pl_1"), reader.playlists().first().map { it.id })
        val short = reader.home(limit = 1).first()
        assertEquals(listOf("al_3"), ids(short.recentlyAdded))
        assertEquals("Recently Played reads its limit, nothing more", listOf("al_3"), ids(short.recentlyPlayed))
        val recent = reader.home(limit = 1, recentLimit = 2).first()
        assertEquals("New in Library keeps its own limit", listOf("al_3"), ids(recent.recentlyAdded))
        assertEquals("Recently Played reads its own", listOf("al_3", "al_1"), ids(recent.recentlyPlayed))
    }

    /** BP-CONN-28: the feed's points make Continue Listening and the pie of a started album; the last moved point first. */
    @Test(timeout = 20_000) fun resumePointsFillContinueAndMarkRecentlyPlayedUnfinished() = runBlocking {
        synced()
        fake.pages["c_3"] = { page("changes", "c_4", false,
            resume("al_1", "so_12", 1, positionMs = 30_000, updatedAt = "2026-11-20T10:00:00.000Z"),
            resume("al_5", "so_51", 0, updatedAt = "2026-11-21T10:00:00.000Z")) }
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        val home = reader.home().first()
        assertEquals("the newest point first; al_5 has a point without a start", listOf("al_5", "al_1"),
            home.continueListening.map { it.album.id })
        assertEquals(listOf("so_51", "so_12"), home.continueListening.map { it.resumeSongId })
        assertEquals(listOf(0, 1), home.continueListening.map { it.index })
        assertTrue(home.continueListening.all { it.album.progress == AlbumProgress.UNFINISHED })
        assertEquals("only started albums", listOf("al_3", "al_1"), ids(home.recentlyPlayed))
        val al1 = home.recentlyPlayed.single { it.id == "al_1" }
        assertEquals(AlbumProgress.UNFINISHED, al1.progress)
        assertEquals(AlbumResume("so_12", 1, 30_000, 180_000), al1.resume)
        assertNull(home.recentlyPlayed.single { it.id == "al_3" }.progress)

        fake.pages["c_4"] = { page("changes", "c_5", false, delete("resume", "album:al_1")) }
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        val after = reader.home().first()
        assertEquals(listOf("al_5"), after.continueListening.map { it.album.id })
        assertNull("a deleted point: no pie, not \"finished\" either", after.recentlyPlayed.single { it.id == "al_1" }.progress)
    }

    /**
     * An ordinary `changes` page moves the car's Continue and Recently Played (the car reloads on
     * this) while the tree's refresh mark stays as it is.
     */
    @Test(timeout = 20_000) fun anOrdinaryChangesPageMovesTheCarShelvesButNotTheTreeMark() = runBlocking {
        synced()
        val mark = reader.treeMark.first()
        assertEquals(CarShelves(emptyList(), listOf("al_3", "al_1")), reader.carShelves(10).first())
        fake.pages["c_3"] = { page("changes", "c_4", false,
            resume("al_1", "so_12", 1, updatedAt = "2026-11-20T10:00:00.000Z"),
            userdata("album:al_2", rating = 0, playCount = 1, lastStartedAt = "2026-12-03T21:00:00.000Z")) }
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        assertEquals(CarShelves(listOf("al_1" to "so_12"), listOf("al_2", "al_3", "al_1")), reader.carShelves(10).first())
        assertEquals("only a new snapshot moves the tree mark", mark, reader.treeMark.first())
        fake.pages["c_4"] = { page("changes", "c_5", false, resume("al_1", "so_13", 2, updatedAt = "2026-11-20T11:00:00.000Z")) }
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        assertEquals(listOf("al_1" to "so_13"), reader.carShelves(10).first().continueListening)
    }

    /**
     * Best New from the index (BP-LIST-02, §4.5/§5.1/§5.2): the albums rated 4 or 5 by Segno's `releaseKey`, then id,
     * bytewise. al_4 "7f3a" comes before al_1 "8a" (bytes, not numbers or length); al_1 and al_3 share "8a" (by id);
     * an undated album's key sorts last ("ff", Segno's), a key-less row (an older server) after it. A rating moves an
     * album in and out, at once and in place.
     */
    @Test(timeout = 20_000) fun bestNewIsTheRatedAlbumsInReleaseKeyThenIdOrder() = runBlocking {
        synced()
        assertEquals("al_2 and al_5 are unrated", listOf("al_4", "al_1", "al_3"), ids(reader.albums(IndexSort.HIGHLIGHTS).first()))
        assertTrue("no letter runs", reader.albumList(IndexSort.HIGHLIGHTS).first().runs.isEmpty())
        assertEquals("Home's shelf is the same list", listOf("al_4", "al_1", "al_3"), ids(reader.home().first().bestNew))
        assertEquals("Home reads its own limit", listOf("al_4", "al_1"), ids(reader.home(bestNewLimit = 2).first().bestNew))
        fake.pages["c_3"] = { page("changes", "c_4", false,
            userdata("album:al_5", rating = 5, playCount = 0, lastPlayedAt = null), userdata("album:al_2", rating = 4, playCount = 0, lastPlayedAt = null),
            userdata("album:al_4", rating = 3, playCount = 2),
            album("al_6", "Delta", "D01", listOf("ar_a"), "2026-01-08T00:00:00.000Z", "null", null, null, 0, 4, null, 1)) }
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        assertEquals("al_4 out; al_2 and al_5 in at their keys; the key-less al_6 last", listOf("al_2", "al_1", "al_3", "al_5", "al_6"),
            ids(reader.albums(IndexSort.HIGHLIGHTS).first()))
        fake.pages["c_4"] = { page("changes", "c_5", false, userdata("album:al_4", rating = 4, playCount = 2)) }
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        assertEquals("back in at its place", listOf("al_2", "al_4", "al_1", "al_3", "al_5", "al_6"), ids(reader.home().first().bestNew))
    }

    /**
     * Best New's year headings come from the index's tiles (no `json` decode): `releaseDate`'s year, else
     * `originalReleaseDate`'s, else `year` (§5.2), while the tile keeps showing its own year ([Album.releaseYear]).
     */
    @Test(timeout = 20_000) fun bestNewTilesCarryTheYearSegnoOrdersBy() = runBlocking {
        scriptLibrary()
        fake.pages["c_2"] = { page("changes", "c_3", false, delete("song", "so_14"),
            album("al_7", "Reissue", "R01", listOf("ar_a"), "2026-01-09T00:00:00.000Z", """{"year":2024,"month":5}""", 1999, null, 0, 5,
                null, 1, releaseKey = "70", originalReleaseDate = """{"year":1971}"""),
            album("al_8", "Original", "O01", listOf("ar_a"), "2026-01-09T00:00:00.000Z", "null", 2003, null, 0, 5,
                null, 1, releaseKey = "fe", originalReleaseDate = """{"year":1968}"""),
            album("al_9", "Year", "Y01", listOf("ar_a"), "2026-01-09T00:00:00.000Z", "null", 2005, null, 0, 5, null, 1, releaseKey = "fd")) }
        open()
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        val years = reader.albums(IndexSort.HIGHLIGHTS).first().associate { it.id to (it.highlightsYear to it.releaseYear) }
        assertEquals("releaseDate first; the tile shows the original", 2024 to 1971, years["al_7"])
        assertEquals("no releaseDate: the original release", 1968 to 1968, years["al_8"])
        assertEquals("only a year", 2005 to 2005, years["al_9"])
        assertEquals("releaseDate alone", 2001 to 2001, years["al_1"])
    }

    // ---- album and playlist pages ----

    @Test(timeout = 20_000) fun theAlbumPageListsVisibleSongsByDiscThenTrack() = runBlocking {
        synced()
        val page = reader.album("al_1").first()!!
        assertEquals("al_1", page.album.id)
        assertEquals("so_14 is hidden", listOf("so_11", "so_12", "so_13"), page.songs.map { it.id })
        assertNull(reader.album("al_missing").first())
    }

    /**
     * wide-layouts §2 (§4.5/§8): the album page reads its own resume point, whatever its age: Continue Listening holds only the
     * newest 20 ([io.github.segno_app.core.segno.ALBUM_RESUME_SHELF_LIMIT]), the page is not limited by it.
     */
    @Test(timeout = 20_000) fun theAlbumPageHasItsOwnPointBeyondTheNewestTwenty() = runBlocking {
        synced()
        val newer = (1..20).map { "al_n$it" }
        fake.pages["c_3"] = { page("changes", "c_4", false,
            *newer.map { album(it, "Newer $it", "N$it", listOf("ar_a"), "2026-02-01T00:00:00.000Z", "null", null, null, 0, 0, null, 1) }.toTypedArray(),
            resume("al_1", "so_12", 1, positionMs = 69_000, updatedAt = "2026-11-01T10:00:00.000Z"),
            *newer.mapIndexed { i, id -> resume(id, "so_x$i", 0, updatedAt = "2026-11-${10 + i}T10:00:00.000Z") }.toTypedArray()) }
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        assertFalse("the oldest point is off the shelf", "al_1" in reader.home().first().continueListening.map { it.album.id })
        val page = reader.album("al_1").first()!!
        assertEquals(AlbumResume("so_12", 1, 69_000, 180_000), page.album.resume)
        assertEquals(AlbumProgress.UNFINISHED, page.album.progress)
        assertNull("no point: none on the page", reader.album("al_2").first()!!.album.resume)
    }

    /** The page's point follows the feed: it moves, a `delete` clears it, and a point on a song the page lacks stays as Segno sent it. */
    @Test(timeout = 20_000) fun theAlbumPagesPointFollowsTheFeed() = runBlocking {
        synced()
        fake.pages["c_3"] = { page("changes", "c_4", false, resume("al_1", "so_12", 1, positionMs = 30_000)) }
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        assertEquals(30_000L, reader.album("al_1").first()!!.album.resume?.positionMs)
        fake.pages["c_4"] = { page("changes", "c_5", false, resume("al_1", "so_13", 2, positionMs = 5_000)) }
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        assertEquals(AlbumResume("so_13", 2, 5_000, 180_000), reader.album("al_1").first()!!.album.resume)
        fake.pages["c_5"] = { page("changes", "c_6", false, delete("resume", "album:al_1"),
            resume("al_3", "so_unknown", 4, positionMs = 1_000)) }
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        assertNull("the feed cleared it", reader.album("al_1").first()!!.album.resume)
        // An unknown song: the page carries the point; the app's one rule (albumResumeIndex) then offers nothing.
        val al3 = reader.album("al_3").first()!!
        assertEquals("so_unknown", al3.album.resume?.songId)
        assertFalse(al3.songs.any { it.id == "so_unknown" })
    }

    @Test(timeout = 20_000) fun thePlaylistPageJoinsTheStoredSongIdsWithTheVisibleSongs() = runBlocking {
        synced()
        val page = reader.playlist("pl_1").first()!!
        assertEquals("Mix", page.playlist.name)
        assertEquals("position order, duplicates kept, hidden so_14 left out", listOf("so_32", "so_11", "so_32"), page.songs.map { it.id })
        assertEquals(emptyList<String>(), reader.playlist("pl_2").first()!!.songs.map { it.id })
        assertNull(reader.playlist("pl_missing").first())
    }

    // ---- the artist page ----

    @Test(timeout = 20_000) fun withoutAStoredOrderTheArtistPageListsItsAlbumsBySortKey() = runBlocking {
        synced()
        val page = reader.artist("ar_b").first()!!
        assertEquals("Beta", page.artist.name)
        // Own albums first, then the appears-on ones, each by sortKey (not mixed).
        assertEquals("own al_4 and al_3 by sortKey, then al_1 (a track on it)", listOf("al_4", "al_3", "al_1"), ids(page.albums))
        assertEquals(setOf("al_1"), page.appearsOn)
        val guest = reader.artist("ar_g").first()!!
        assertEquals(listOf("al_3"), ids(guest.albums))
        assertEquals(setOf("al_3"), guest.appearsOn)
        assertNull(reader.artist("ar_missing").first())
    }

    @Test(timeout = 20_000) fun theStoredIncludeAlbumsOrderComesFirstThenTheAlbumsItLacks() = runBlocking {
        synced()
        assertTrue("never opened", reader.needsArtistOrder("ar_b"))
        val answer = ArtistAlbums(Artist("ar_b", "Beta"), listOf(
            ArtistAlbum(Album("al_3", "Charlie"), appearsOn = false),
            ArtistAlbum(Album("al_gone", "Not in the index"), appearsOn = false),
            ArtistAlbum(Album("al_1", "Bravo"), appearsOn = true)))
        reader.storeArtistOrder(answer, "g_1")
        val page = withTimeout(5_000) { reader.artist("ar_b").first { it != null && ids(it.albums).first() == "al_3" } }!!
        assertEquals("stored order (al_gone skipped), then al_4 which it lacks", listOf("al_3", "al_1", "al_4"), ids(page.albums))
        assertEquals(setOf("al_1"), page.appearsOn)
        assertFalse("stored for the index's generation", reader.needsArtistOrder("ar_b"))
        reader.storeArtistOrder(answer, "g_0")
        assertTrue("stored for another generation", reader.needsArtistOrder("ar_b"))
    }

    // ---- row mapping into today's types ----

    @Test(timeout = 20_000) fun rowsMapIntoTodaysTypesWithCreditCoverIdAndCounts() = runBlocking {
        synced()
        val albums = reader.albums(IndexSort.NAME).first().associateBy { it.id }
        val al4 = albums.getValue("al_4")
        assertEquals("1984", al4.name)
        assertEquals("Beta & !!!", al4.artistName)
        assertEquals(listOf(ArtistReference("ar_b", "Beta"), ArtistReference("ar_0", "!!!")), al4.artists)
        assertEquals(listOf(CreditPiece("Beta", "ar_b"), CreditPiece(" & "), CreditPiece("!!!", "ar_0")), al4.credit)
        assertEquals("the cover key is the coverId", "cv_4", al4.artworkId)
        assertEquals(1, al4.songCount)
        assertEquals(180, al4.duration)
        assertEquals(2010, al4.year)
        assertEquals(5, al4.userRating)
        assertEquals(2, al4.playCount)
        assertEquals(3, albums.getValue("al_1").songCount)
        assertNull("no cover: our own picture", albums.getValue("al_3").artworkId)

        val songs = reader.album("al_1").first()!!.songs.associateBy { it.id }
        val so11 = songs.getValue("so_11")
        assertEquals("Song so_11", so11.title)
        assertEquals("al_1", so11.albumId)
        assertEquals(1, so11.track)
        assertEquals(1, so11.discNumber)
        assertEquals(180, so11.duration)
        assertEquals("Alpha Band & Beta", so11.artistName)
        assertEquals(listOf(CreditPiece("Alpha Band", "ar_a"), CreditPiece(" & "), CreditPiece("Beta", "ar_b")), so11.credit)
        assertEquals("cv_1", so11.albumArtworkId)
        assertNull(reader.album("al_3").first()!!.songs.first().albumArtworkId)

        val artists = reader.artists().first().associateBy { it.id }
        assertEquals("Alpha Band", artists.getValue("ar_a").name)
        assertEquals(3, artists.getValue("ar_a").albumCount)
        assertEquals("cv_ar_a", artists.getValue("ar_a").coverArt)
        assertNull(artists.getValue("ar_b").coverArt)

        val playlists = reader.playlists().first().associateBy { it.id }
        assertEquals(3, playlists.getValue("pl_1").songCount)
        assertEquals(540, playlists.getValue("pl_1").duration)
        assertEquals("cv_p1", playlists.getValue("pl_1").coverArt)
        assertNull(playlists.getValue("pl_2").coverArt)
    }

    @Test(timeout = 20_000) fun aUserdataChangeRedrawsTheReadsWithTheColumnsLaidOverTheObject() = runBlocking {
        synced()
        val played = reader.albums(IndexSort.RECENT)
        assertEquals(listOf("al_3", "al_1"), ids(played.first()))
        val redraw = async { withTimeout(5_000) { played.first { it.firstOrNull()?.id == "al_2" } } }
        fake.pages["c_3"] = { page("changes", "c_4", false,
            userdata("album:al_2", rating = 3, playCount = 7, lastStartedAt = "2026-11-18T20:00:00.000Z")) }
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        val started = redraw.await()
        assertEquals("al_2 started on 11-18 comes first", listOf("al_2", "al_3", "al_1"), ids(started))
        assertEquals("2026-11-18T20:00:00Z", started.first().played)
        val al2 = reader.albums(IndexSort.NAME).first().single { it.id == "al_2" }
        assertEquals(3, al2.userRating)
        assertEquals(7, al2.playCount)
    }

    // ---- Unusual answers ----

    private fun assertRunsCover(size: Int, runs: List<LibrarySection>) {
        var next = 0
        for (run in runs) { assertEquals("runs are contiguous", next, run.start); next += run.count }
        assertEquals("the runs cover exactly the list", size, next)
    }

    /** A list and its letter runs are one read, so after a sync that removes albums no run points past the list. */
    @Test(timeout = 20_000) fun theLetterRunsAlwaysCoverTheListAfterASyncChangesIt() = runBlocking {
        synced()
        val seen = java.util.concurrent.CopyOnWriteArrayList<AlbumList>()
        val albums = launch { reader.albumList(IndexSort.NAME).collect { seen += it } }
        val artists = java.util.concurrent.CopyOnWriteArrayList<ArtistList>()
        val artistJob = launch { reader.artistList().collect { artists += it } }
        withTimeout(5_000) { while (seen.isEmpty() || artists.isEmpty()) kotlinx.coroutines.delay(10) }
        fake.pages["c_3"] = { page("changes", "c_4", false, delete("album", "al_3"), delete("album", "al_4")) }
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        withTimeout(5_000) { while (seen.last().albums.size != 3) kotlinx.coroutines.delay(10) }
        albums.cancel(); artistJob.cancel()
        for (list in seen) assertRunsCover(list.albums.size, list.runs)
        for (list in artists) assertRunsCover(list.artists.size, list.runs)
        assertEquals(listOf(LibrarySection("A", 1, 0), LibrarySection("B", 1, 1), LibrarySection("C", 1, 2)), seen.last().runs)
    }

    /** A first sync that fails turns the loading gate into the failed state; once complete, failures change nothing. */
    @Test(timeout = 20_000) fun theGateFailsOnlyWhileNoSnapshotHasCompleted() = runBlocking {
        scriptLibrary()
        open()
        val failed = kotlinx.coroutines.flow.MutableStateFlow(false)
        val gated = IndexReader(store, failed)
        assertEquals(IndexGate(complete = false, failed = false), gated.gate.first())
        assertTrue(gated.gate.first().loading)
        failed.value = true
        assertEquals(IndexGate(complete = false, failed = true), gated.gate.first())
        assertFalse(gated.gate.first().loading)
        failed.value = false // a retry runs again
        assertTrue(gated.gate.first().loading)
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        failed.value = true
        assertEquals(IndexGate(complete = true, failed = false), withTimeout(5_000) { gated.gate.first { it.complete } })
    }

    /** An observer follows the fresh file after a quarantine and ends only when the store closes. */
    @Test(timeout = 20_000) fun anObserverFollowsTheFreshFileAfterAQuarantineAndEndsOnClose() = runBlocking {
        synced()
        val seen = kotlinx.coroutines.channels.Channel<Boolean>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val job = launch { reader.complete.collect { seen.send(it) } }
        assertTrue(withTimeout(5_000) { seen.receive() })
        store.quarantineNow()
        assertFalse("the fresh file has no index yet", withTimeout(5_000) { seen.receive() })
        assertTrue(LibrarySync(fake.client(), store, 500).run())
        assertTrue("the fresh file's writes are followed", withTimeout(5_000) { seen.receive() })
        store.close()
        withTimeout(5_000) { job.join() }
        assertTrue("ended without an error", job.isCompleted && !job.isCancelled)
    }

    /** A read of a closed store is null, not an exception. */
    @Test(timeout = 20_000) fun firstOrNullOfAClosedStoreIsNull() = runBlocking {
        synced()
        store.close()
        assertNull(reader.album("al_1").firstOrNull())
    }

    // ---- list column projection (ADR-014 §4 "List screens read a column projection") ----

    /** What an album tile and the list's sections read. */
    private fun tile(a: Album) = listOf(a.id, a.name, a.artistName, a.artworkId, a.userRating, a.playCount, a.played, a.created,
        a.year, a.releaseYear, a.songCount)
    /** What an artist row reads. */
    private fun tile(a: Artist) = listOf(a.id, a.name, a.coverArt, a.albumCount)

    /**
     * The Albums and Artists lists (every sort, with their letter runs) and Home's album shelves map from columns only: with
     * every stored `json` made unreadable they still read, with the same tile fields. Pages keep decoding `json`.
     */
    @Test(timeout = 20_000) fun theListsReadColumnsOnly() = runBlocking {
        synced()
        val sorts = IndexSort.entries
        val albumsBefore = sorts.associateWith { reader.albumList(it).first() }
        val artistsBefore = reader.artistList().first()
        val homeBefore = reader.home().first()
        exec("UPDATE idx_albums SET json = ?", "not json")
        exec("UPDATE idx_artists SET json = ?", "not json")
        for (sort in sorts) {
            val after = withTimeout(5_000) { reader.albumList(sort).first() }
            assertEquals("$sort tiles", albumsBefore.getValue(sort).albums.map(::tile), after.albums.map(::tile))
            assertEquals("$sort runs", albumsBefore.getValue(sort).runs, after.runs)
        }
        val artistsAfter = withTimeout(5_000) { reader.artistList().first() }
        assertEquals(artistsBefore.artists.map(::tile), artistsAfter.artists.map(::tile))
        assertEquals(artistsBefore.runs, artistsAfter.runs)
        val homeAfter = withTimeout(5_000) { reader.home().first() }
        assertEquals(homeBefore.recentlyAdded.map(::tile), homeAfter.recentlyAdded.map(::tile))
        assertEquals(homeBefore.recentlyPlayed.map(::tile), homeAfter.recentlyPlayed.map(::tile))
    }

    /** The projection keeps the tiles' values: credit-based artist line, cover id, user-data columns over the object. */
    @Test(timeout = 20_000) fun theProjectedTilesKeepTheirValues() = runBlocking {
        synced()
        val bravo = reader.albums(IndexSort.NAME).first().first { it.id == "al_1" }
        assertEquals(listOf("al_1", "Bravo", "Alpha Band", "cv_1", 4, 5), listOf(bravo.id, bravo.name, bravo.artistName, bravo.artworkId,
            bravo.userRating, bravo.playCount))
        assertEquals(2001, bravo.releaseYear)
        val beta = reader.artists().first().first { it.id == "ar_b" }
        assertEquals(listOf("ar_b", "Beta", null, 2), tile(beta))
    }
}
