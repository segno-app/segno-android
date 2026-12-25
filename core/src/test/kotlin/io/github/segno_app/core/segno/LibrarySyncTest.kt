package io.github.segno_app.core.segno

import androidx.room.Room
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.RESET
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.album
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.artist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.delete
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.notModified
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.page
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.playlist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.problem
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.resume
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.song
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.userdata
import io.github.segno_app.store.LibraryDatabase
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-014 §2, §3: LibrarySync against a scripted Segno (§5.1 feed, §5.2 `fields=id`, §5.4 letters)
 * and a real `library.db` (bundled SQLite). The index is read with plain SQL over the ADR's tables and columns, the way
 * the readers see it. Synthetic ids only.
 */
class LibrarySyncTest {
    @get:Rule val tmp = TemporaryFolder()
    private val fake = FakeSegnoFeed()
    private val stores = mutableListOf<LibraryStore>()
    private lateinit var store: LibraryStore
    /** Released in [close] so a blocked fake answer never outlives the test. */
    private val gate = CountDownLatch(1)

    @After fun close() {
        gate.countDown()
        stores.forEach { it.close() }
        fake.close()
    }

    private fun build(path: String): LibraryDatabase =
        LibraryDatabase.open(Room.databaseBuilder<LibraryDatabase>(path), BundledSQLiteDriver(), Dispatchers.IO)

    private fun openStore(name: String = "library.db") = LibraryStore(File(tmp.root, name), ::build).also { stores += it; store = it }

    private fun sync(pageSize: Int = 2) = LibrarySync(fake.client(), store, pageSize)

    // ---- reading the index ----

    private suspend fun <T> rows(sql: String, vararg args: String, row: (SQLiteStatement) -> T): List<T> {
        var failure: Throwable? = null
        val result = store.use(null as List<T>?) { db ->
            try {
                db.useReaderConnection { connection ->
                    connection.usePrepared(sql) { statement ->
                        args.forEachIndexed { i, value -> statement.bindText(i + 1, value) }
                        buildList { while (statement.step()) add(row(statement)) }
                    }
                }
            } catch (e: Exception) { failure = e; null }
        }
        return result ?: throw AssertionError("index read failed: $sql", failure)
    }

    private suspend fun ids(table: String) = rows("SELECT id FROM $table ORDER BY id") { it.getText(0) }
    private suspend fun songsOf(albumId: String) =
        rows("SELECT id FROM idx_songs WHERE albumId = ? ORDER BY disc, track IS NULL, track, sortTitle, id", albumId) { it.getText(0) }
    private suspend fun playlistSongs(playlistId: String) = rows(
        "SELECT p.songId FROM idx_playlist_songs p JOIN idx_songs s ON s.id = p.songId WHERE p.playlistId = ? ORDER BY p.position", playlistId,
    ) { it.getText(0) }
    private suspend fun albumArtists(albumId: String) =
        rows("SELECT artistId FROM idx_album_artists WHERE albumId = ? ORDER BY position", albumId) { it.getText(0) }
    private suspend fun songArtists(songId: String) =
        rows("SELECT artistId FROM idx_song_artists WHERE songId = ? ORDER BY artistId", songId) { it.getText(0) }
    private suspend fun text(sql: String, vararg args: String): String? = rows(sql, *args) { if (it.isNull(0)) null else it.getText(0) }.singleOrNull()
    private suspend fun long(sql: String, vararg args: String): Long? = rows(sql, *args) { if (it.isNull(0)) null else it.getLong(0) }.singleOrNull()

    private data class SyncRow(val cursor: String?, val phase: String?, val etag: String?, val epoch: Long, val complete: Boolean,
        val generation: String?)

    private suspend fun state(): SyncRow? = rows("SELECT cursor, phase, etag, epoch, complete, generation FROM idx_sync_state") { s ->
        fun t(i: Int) = if (s.isNull(i)) null else s.getText(i)
        SyncRow(t(0), t(1), t(2), s.getLong(3), s.getLong(4) != 0L, t(5))
    }.singleOrNull()

    /** The whole index content without epochs (equal for an interrupted and an uninterrupted run). */
    private suspend fun dump(): List<String> =
        listOf("idx_artists", "idx_albums", "idx_songs", "idx_playlists").flatMap { t -> rows("SELECT id, json FROM $t ORDER BY id") { "$t ${it.getText(0)} ${it.getText(1)}" } } +
            rows("SELECT albumId, artistId, position FROM idx_album_artists ORDER BY albumId, position") { "aa ${it.getText(0)} ${it.getText(1)} ${it.getLong(2)}" } +
            rows("SELECT songId, artistId FROM idx_song_artists ORDER BY songId, artistId") { "sa ${it.getText(0)} ${it.getText(1)}" } +
            rows("SELECT playlistId, position, songId FROM idx_playlist_songs ORDER BY playlistId, position") { "ps ${it.getText(0)} ${it.getLong(1)} ${it.getText(2)}" } +
            rows("SELECT albumId, songId, songIndex, positionMs, updatedAt FROM idx_resume ORDER BY albumId") { "rp ${it.getText(0)} ${it.getText(1)} ${it.getLong(2)} ${it.getLong(3)} ${it.getLong(4)}" } +
            rows("SELECT id, rating, playCount, sortKey, letter FROM idx_albums ORDER BY id") { "ud ${it.getText(0)} ${it.getLong(1)} ${it.getLong(2)} ${if (it.isNull(3)) "-" else it.getText(3)} ${if (it.isNull(4)) "-" else it.getText(4)}" } +
            listOfNotNull(state()?.let { "state ${it.cursor} ${it.phase} ${it.complete} ${it.generation}" })

    // ---- the synthetic library ----

    /**
     * Three snapshot pages, then the first `changes` page (which replays al_1, as §5.1 allows):
     * ar_1, ar_2; al_1 (ar_1; so_1..so_3, so_3 also by ar_2), al_2 (ar_2; so_4); pl_1 = so_3, so_2, so_1; userdata so_1;
     * a resume point on al_1 (so_2).
     * Name order from the objects' `sortKey` (§4.5): al_2 ("A617263") before al_1 ("B627269676874"), ar_2 ("N6e30") before ar_1 ("N6e31").
     */
    private fun scriptSnapshot() {
        fake.pages[""] = { page("snapshot", "c_1", true, artist("ar_1", sortKey = "N6e31"), artist("ar_2", sortKey = "N6e30"),
            album("al_1", name = "Bright", songCount = 3, sortKey = "B627269676874"), album("al_2", name = "Arc", artists = listOf("ar_2"), sortKey = "A617263")) }
        fake.pages["c_1"] = { page("snapshot", "c_2", true, song("so_1", "al_1", 1), song("so_2", "al_1", 2),
            song("so_3", "al_1", 3, artists = listOf("ar_1", "ar_2")), song("so_4", "al_2", 1, artists = listOf("ar_2"))) }
        fake.pages["c_2"] = { page("snapshot", "c_3", true, playlist("pl_1", listOf("so_3", "so_2", "so_1")),
            userdata("song:so_1", rating = 5, playCount = 3), resume("al_1", "so_2", 1, positionMs = 30_000)) }
        fake.pages["c_3"] = { page("changes", "c_4", false, album("al_1", name = "Bright", songCount = 3, sortKey = "B627269676874")) }
        fake.counts = """{"artists":2,"albums":2,"songs":4,"playlists":1}"""
    }

    /** The scripted snapshot, applied: the index at cursor c_4, complete, generation g_1. */
    private suspend fun synced(pageSize: Int = 2): LibrarySync {
        scriptSnapshot()
        openStore()
        return sync(pageSize).also { assertTrue("first run ends caught up", it.run()) }
    }

    // ---- snapshot ----

    @Test(timeout = 20_000) fun aSnapshotOverSeveralPagesStoresTheCursorPerPageAndCompletesAtTheChangesBoundary() = runBlocking {
        scriptSnapshot()
        openStore()
        val sync = sync()
        val seen = CopyOnWriteArrayList<String>()
        fake.beforeChanges = { cursor ->
            runBlocking {
                val s = state()
                seen += "${cursor ?: "-"}: ${s?.cursor} ${s?.phase} ${s?.complete} ${sync.status.value}"
            }
        }
        assertTrue(sync.run())
        assertEquals(listOf(
            "-: null null null ${LibrarySync.Status.Syncing(firstSnapshot = true)}",
            "c_1: c_1 snapshot false ${LibrarySync.Status.Syncing(firstSnapshot = true)}",
            "c_2: c_2 snapshot false ${LibrarySync.Status.Syncing(firstSnapshot = true)}",
            "c_3: c_3 snapshot false ${LibrarySync.Status.Syncing(firstSnapshot = true)}",
        ), seen)
        val end = state()!!
        assertEquals("c_4", end.cursor)
        assertEquals("changes", end.phase)
        assertEquals("\"c_4\"", end.etag)
        assertTrue("complete after the snapshot → changes boundary", end.complete)
        assertEquals(LibrarySync.Status.Idle, sync.status.value)
        assertEquals(listOf(null, "c_1", "c_2", "c_3"), fake.feedCursors())
        assertTrue("limit = pageSize", fake.feedRequests().all { it.requestUrl!!.queryParameter("limit") == "2" })
        assertTrue("no If-None-Match in phase snapshot", fake.feedRequests().all { it.getHeader("If-None-Match") == null })

        assertEquals(listOf("ar_1", "ar_2"), ids("idx_artists"))
        assertEquals(listOf("al_1", "al_2"), ids("idx_albums"))
        assertEquals(listOf("so_1", "so_2", "so_3"), songsOf("al_1"))
        assertEquals(listOf("so_4"), songsOf("al_2"))
        assertEquals(listOf("so_3", "so_2", "so_1"), playlistSongs("pl_1"))
        assertEquals(listOf("ar_1"), albumArtists("al_1"))
        assertEquals(listOf("ar_2"), albumArtists("al_2"))
        assertEquals(listOf("ar_1", "ar_2"), songArtists("so_3"))
        assertEquals(5L, long("SELECT rating FROM idx_songs WHERE id = 'so_1'"))
        assertEquals(3L, long("SELECT playCount FROM idx_songs WHERE id = 'so_1'"))
        assertNotNull(text("SELECT lastPlayedAt FROM idx_songs WHERE id = 'so_1'"))
        assertEquals("the snapshot's resume item", listOf("al_1"), resumeIds())
    }

    /**
     * Test plan "Columns": `contentHash`, `accent`, `coverId`, `releaseKey` (the app's yyyymmdd), Segno's `releaseKey`
     * (BP-LIST-02, as sent), `songCount` come from the upsert.
     */
    @Test(timeout = 20_000) fun upsertsWriteTheIndexColumns() = runBlocking {
        synced()
        assertEquals("hash-so_2", text("SELECT contentHash FROM idx_songs WHERE id = 'so_2'"))
        assertEquals("cv_al_1", text("SELECT coverId FROM idx_albums WHERE id = 'al_1'"))
        assertTrue(text("SELECT accent FROM idx_albums WHERE id = 'al_1'")!!.contains("segno-artwork-accent"))
        assertNull("no accent without one in the feed", text("SELECT accent FROM idx_artists WHERE id = 'ar_1'"))
        assertEquals("releaseDate {2001, 3} as yyyymmdd", 20010300L, long("SELECT releaseKey FROM idx_albums WHERE id = 'al_1'"))
        assertEquals("Segno's key as sent", "0a1b", text("SELECT segnoReleaseKey FROM idx_albums WHERE id = 'al_1'"))
        assertEquals(3L, long("SELECT songCount FROM idx_albums WHERE id = 'al_1'"))
        assertEquals("Bright", text("SELECT name FROM idx_albums WHERE id = 'al_1'"))
        assertEquals(1L, long("SELECT version FROM idx_playlists WHERE id = 'pl_1'"))
        assertTrue(text("SELECT json FROM idx_songs WHERE id = 'so_1'")!!.contains("\"contentHash\":\"hash-so_1\""))
    }

    // ---- idempotence and user data ----

    @Test(timeout = 20_000) fun replaysUnknownDeletesAndUnknownUserdataAreHarmless() = runBlocking {
        val sync = synced()
        val before = dump()
        fake.pages["c_4"] = { page("changes", "c_5", false,
            album("al_1", name = "Bright", songCount = 3, sortKey = "B627269676874"), song("so_2", "al_1", 2),
            delete("song", "so_unknown"), delete("album", "al_unknown"), delete("playlist", "pl_unknown"),
            userdata("song:so_unknown", rating = 2, playCount = 9), userdata("album:al_unknown", rating = 2, playCount = 9),
            """{"op":"upsert","type":"genre","id":"ge_1","data":{"name":"Jazz"}}""",
            """{"op":"merge","type":"album","id":"al_1","data":{}}""") }
        assertTrue(sync.run())
        assertEquals(LibrarySync.Status.Idle, sync.status.value)
        assertEquals(before.map { it.replace("c_4", "c_5") }, dump())
        assertEquals("c_5", state()!!.cursor)
    }

    @Test(timeout = 20_000) fun userdataUpdatesOnlyTheColumnsAndALaterUpsertOverridesThem() = runBlocking {
        val sync = synced()
        val json = text("SELECT json FROM idx_albums WHERE id = 'al_1'")
        fake.pages["c_4"] = { page("changes", "c_5", false,
            userdata("album:al_1", rating = 4, playCount = 12, lastStartedAt = "2026-11-18T21:00:00.000Z")) }
        assertTrue(sync.run())
        assertEquals(4L, long("SELECT rating FROM idx_albums WHERE id = 'al_1'"))
        assertEquals(12L, long("SELECT playCount FROM idx_albums WHERE id = 'al_1'"))
        assertEquals("an album start: the last start too", java.time.Instant.parse("2026-11-18T21:00:00.000Z").toEpochMilli(),
            long("SELECT lastStartedAt FROM idx_albums WHERE id = 'al_1'"))
        assertEquals("the entity JSON is not rewritten by userdata", json, text("SELECT json FROM idx_albums WHERE id = 'al_1'"))
        assertEquals("Bright", text("SELECT name FROM idx_albums WHERE id = 'al_1'"))
        fake.pages["c_5"] = { page("changes", "c_6", false, album("al_1", name = "Bright", songCount = 3, rating = 2, playCount = 1, sortKey = "B627269676874")) }
        assertTrue(sync.run())
        assertEquals(2L, long("SELECT rating FROM idx_albums WHERE id = 'al_1'"))
        assertEquals(1L, long("SELECT playCount FROM idx_albums WHERE id = 'al_1'"))
        assertNull("the upsert's lastStartedAt (null) wins", long("SELECT lastStartedAt FROM idx_albums WHERE id = 'al_1'"))
    }

    /** BP-CONN-28: an artist's userdata carries its newest album start too. */
    @Test(timeout = 20_000) fun artistUserdataCarriesTheLastStart() = runBlocking {
        val sync = synced()
        fake.pages["c_4"] = { page("changes", "c_5", false,
            userdata("artist:ar_1", rating = 0, playCount = 3, lastStartedAt = "2026-12-03T21:00:00.000Z")) }
        assertTrue(sync.run())
        assertEquals(java.time.Instant.parse("2026-12-03T21:00:00.000Z").toEpochMilli(),
            long("SELECT lastStartedAt FROM idx_artists WHERE id = 'ar_1'"))
        assertEquals(3L, long("SELECT playCount FROM idx_artists WHERE id = 'ar_1'"))
    }

    /** BP-CONN-28 §5.1: `resume` items are the caller's open album points: upserted in place, deleted, swept by a new snapshot. */
    @Test(timeout = 20_000) fun resumeItemsUpsertDeleteAndAreSweptByTheNextSnapshot() = runBlocking {
        val sync = synced()
        fake.pages["c_4"] = { page("changes", "c_5", false, resume("al_1", "so_2", 1), resume("al_2", "so_4", 0, positionMs = 5_000)) }
        assertTrue(sync.run())
        assertEquals(listOf("al_1", "al_2"), resumeIds())
        assertEquals("so_2", text("SELECT songId FROM idx_resume WHERE albumId = 'al_1'"))
        assertEquals(1L, long("SELECT songIndex FROM idx_resume WHERE albumId = 'al_1'"))
        assertEquals(61_000L, long("SELECT positionMs FROM idx_resume WHERE albumId = 'al_1'"))
        assertEquals(180_000L, long("SELECT songDurationMs FROM idx_resume WHERE albumId = 'al_1'"))
        assertEquals(java.time.Instant.parse("2026-12-03T20:00:00.000Z").toEpochMilli(),
            long("SELECT updatedAt FROM idx_resume WHERE albumId = 'al_1'"))

        fake.pages["c_5"] = { page("changes", "c_6", false, resume("al_1", "so_3", 2, positionMs = 1_000,
            updatedAt = "2026-12-03T20:05:00.000Z"), delete("resume", "album:al_2"), delete("resume", "album:al_unknown")) }
        assertTrue(sync.run())
        assertEquals("one point per album, the newest; the deleted one is gone", listOf("al_1"), resumeIds())
        assertEquals("so_3", text("SELECT songId FROM idx_resume WHERE albumId = 'al_1'"))
        assertEquals(1_000L, long("SELECT positionMs FROM idx_resume WHERE albumId = 'al_1'"))

        // An older point on a `changes` page (fetched before a live `resume.updated` landed) keeps the newer one.
        fake.pages["c_6"] = { page("changes", "c_7", false, resume("al_1", "so_2", 1, updatedAt = "2026-12-03T20:01:00.000Z")) }
        assertTrue(sync.run())
        assertEquals("so_3", text("SELECT songId FROM idx_resume WHERE albumId = 'al_1'"))

        fake.pages["c_7"] = { page("changes", "c_8", true, RESET) }
        scriptSecondSnapshot("s_1", "s_3")
        assertTrue(sync.run())
        assertEquals("a point the new snapshot does not carry is swept", emptyList<String>(), resumeIds())

        // A new snapshot writes its point as Segno has it, even older than the stored one.
        fake.pages["s_3"] = { page("changes", "c_20", false, resume("al_1", "so_3", 2, updatedAt = "2026-12-05T10:00:00.000Z")) }
        assertTrue(sync.run())
        fake.pages["c_20"] = { page("changes", "c_21", true, RESET) }
        fake.pages[""] = { page("snapshot", "t_1", true, resume("al_1", "so_1", 0, updatedAt = "2026-12-01T10:00:00.000Z")) }
        fake.pages["t_1"] = { page("changes", "t_2", false) }
        assertTrue(sync.run())
        assertEquals("so_1", text("SELECT songId FROM idx_resume WHERE albumId = 'al_1'"))
    }

    private suspend fun resumeIds(): List<String> = rows("SELECT albumId FROM idx_resume ORDER BY albumId") { it.getText(0) }

    /** S1: join rows belong to the album and the song; an artist delete and its return leave them intact. */
    @Test(timeout = 20_000) fun anArtistDeleteAndReturnKeepsTheArtistPagesJoins() = runBlocking {
        val sync = synced()
        fake.pages["c_4"] = { page("changes", "c_5", false, delete("artist", "ar_2")) }
        assertTrue(sync.run())
        assertEquals(listOf("ar_1"), ids("idx_artists"))
        assertEquals(listOf("ar_2"), albumArtists("al_2"))
        assertEquals(listOf("ar_1", "ar_2"), songArtists("so_3"))
        fake.pages["c_5"] = { page("changes", "c_6", false, artist("ar_2", sortKey = "N6e30")) }
        assertTrue(sync.run())
        assertEquals(listOf("ar_1", "ar_2"), ids("idx_artists"))
        assertEquals(listOf("ar_2"), albumArtists("al_2"))
        assertEquals(listOf("ar_1", "ar_2"), songArtists("so_3"))
    }

    // ---- hide and show (§4.4) ----

    @Test(timeout = 20_000) fun aHiddenSongLeavesAlbumAndPlaylistsAndComesBackWithItsUserData() = runBlocking {
        val sync = synced()
        // Segno hides so_2: a song delete plus the album upsert with the visible totals (BP-SCAN-03).
        fake.pages["c_4"] = { page("changes", "c_5", false, delete("song", "so_2"), album("al_1", name = "Bright", songCount = 2, durationMs = 120_000, sortKey = "B627269676874")) }
        assertTrue(sync.run())
        assertEquals(listOf("so_1", "so_3"), songsOf("al_1"))
        assertEquals("gone from the playlist before its upsert arrives", listOf("so_3", "so_1"), playlistSongs("pl_1"))
        assertEquals(emptyList<String>(), songArtists("so_2"))
        assertEquals("display total from the upsert", 2L, long("SELECT songCount FROM idx_albums WHERE id = 'al_1'"))
        assertEquals("index rows count only visible songs", 2L, long("SELECT COUNT(*) FROM idx_songs WHERE albumId = 'al_1'"))
        // Shown again: an upsert with the same id and its user data.
        fake.pages["c_5"] = { page("changes", "c_6", false, song("so_2", "al_1", 2, rating = 4, playCount = 7),
            album("al_1", name = "Bright", songCount = 3, sortKey = "B627269676874")) }
        assertTrue(sync.run())
        assertEquals(listOf("so_1", "so_2", "so_3"), songsOf("al_1"))
        assertEquals("back at its playlist position", listOf("so_3", "so_2", "so_1"), playlistSongs("pl_1"))
        assertEquals(4L, long("SELECT rating FROM idx_songs WHERE id = 'so_2'"))
        assertEquals(7L, long("SELECT playCount FROM idx_songs WHERE id = 'so_2'"))
        assertEquals(listOf("ar_1"), songArtists("so_2"))
    }

    @Test(timeout = 20_000) fun aPlaylistUpsertWithoutTheHiddenSongKeepsItOutAfterItComesBack() = runBlocking {
        val sync = synced()
        fake.pages["c_4"] = { page("changes", "c_5", false, delete("song", "so_2"), playlist("pl_1", listOf("so_3", "so_1"), version = 2)) }
        assertTrue(sync.run())
        fake.pages["c_5"] = { page("changes", "c_6", false, song("so_2", "al_1", 2)) }
        assertTrue(sync.run())
        assertEquals(listOf("so_1", "so_2", "so_3"), songsOf("al_1"))
        assertEquals(listOf("so_3", "so_1"), playlistSongs("pl_1"))
        assertEquals(2L, long("SELECT version FROM idx_playlists WHERE id = 'pl_1'"))
    }

    // ---- 410 and reset: a new snapshot with mark-and-sweep ----

    /** The second snapshot: al_1 renamed; al_2, so_2, so_4, ar_2 gone; pl_1 without so_2. */
    private fun scriptSecondSnapshot(mid: String, end: String) {
        fake.pages[""] = { page("snapshot", mid, true, artist("ar_1"), album("al_1", name = "Renamed", songCount = 2)) }
        fake.pages[mid] = { page("snapshot", "${mid}b", true, song("so_1", "al_1", 1), song("so_3", "al_1", 3)) }
        fake.pages["${mid}b"] = { page("changes", end, false, playlist("pl_1", listOf("so_3", "so_1"), version = 2)) }
    }

    private suspend fun assertSecondSnapshotApplied(cursor: String) {
        assertEquals(listOf("ar_1"), ids("idx_artists"))
        assertEquals(listOf("al_1"), ids("idx_albums"))
        assertEquals(listOf("so_1", "so_3"), ids("idx_songs"))
        assertEquals("Renamed", text("SELECT name FROM idx_albums WHERE id = 'al_1'"))
        assertEquals(emptyList<String>(), albumArtists("al_2"))
        assertEquals(emptyList<String>(), songArtists("so_4"))
        assertEquals(listOf("so_3", "so_1"), playlistSongs("pl_1"))
        val s = state()!!
        assertEquals(cursor, s.cursor)
        assertTrue(s.complete)
    }

    @Test(timeout = 20_000) fun gone410InChangesStartsASnapshotThatKeepsTheOldIndexReadableUntilTheSweep() = runBlocking {
        val sync = synced()
        val epoch = state()!!.epoch
        fake.pages["c_4"] = { problem(410, "cursor_expired") }
        scriptSecondSnapshot("n_1", "n_3")
        val during = CopyOnWriteArrayList<String>()
        fake.beforeChanges = { cursor ->
            if (cursor == "n_1") runBlocking {
                during += ids("idx_albums").joinToString()
                during += songsOf("al_1").joinToString()
                during += ids("idx_artists").joinToString()
                during += "${state()?.complete}"
            }
        }
        assertTrue(sync.run())
        assertEquals(listOf("al_1, al_2", "so_1, so_2, so_3", "ar_1, ar_2", "true"), during)
        assertEquals(listOf(null, "c_1", "c_2", "c_3", "c_4", null, "n_1", "n_1b"), fake.feedCursors())
        assertSecondSnapshotApplied("n_3")
        assertEquals("one bump for the one cursor-less first page", epoch + 1, state()!!.epoch)
    }

    @Test(timeout = 20_000) fun gone410InTheFirstSnapshotRestartsItFromZero() = runBlocking {
        openStore()
        val firstCalls = AtomicInteger()
        fake.pages[""] = {
            if (firstCalls.incrementAndGet() == 1) page("snapshot", "c_1", true, artist("ar_1"), album("al_1"), album("al_2"))
            else page("snapshot", "m_1", true, artist("ar_1"), album("al_1"))
        }
        fake.pages["c_1"] = { problem(410, "cursor_expired") }
        fake.pages["m_1"] = { page("changes", "m_2", false, song("so_1", "al_1", 1)) }
        val sync = sync()
        assertTrue(sync.run())
        assertEquals(listOf(null, "c_1", null, "m_1"), fake.feedCursors())
        assertEquals("al_2 of the abandoned snapshot is swept", listOf("al_1"), ids("idx_albums"))
        assertEquals(listOf("so_1"), ids("idx_songs"))
        assertTrue(state()!!.complete)
        assertEquals("m_2", state()!!.cursor)
    }

    @Test(timeout = 20_000) fun gone410ToACursorlessRequestFailsWithoutALoopAndKeepsTheIndex() = runBlocking {
        val sync = synced()
        val before = dump()
        val epoch = state()!!.epoch
        fake.pages["c_4"] = { problem(410, "cursor_expired") }
        fake.pages[""] = { problem(410, "cursor_expired") }
        assertFalse(sync.run())
        assertTrue(sync.status.value is LibrarySync.Status.Failed)
        assertEquals(listOf("c_4", null), fake.feedCursors().drop(4))
        assertEquals("no page applied, no epoch bump", epoch, state()!!.epoch)
        assertEquals("the old index stays", before.dropLast(1), dump().dropLast(1))
    }

    @Test(timeout = 20_000) fun resetDiscardsTheRestOfThePageAndItsCursorThenSnapshotsWithTheOldIndexVisible() = runBlocking {
        val sync = synced()
        fake.pages["c_4"] = { page("changes", "c_5", true, userdata("song:so_1", rating = 1, playCount = 4), RESET, album("al_9")) }
        fake.pages["c_5"] = { page("changes", "c_6", false, album("al_8")) }
        scriptSecondSnapshot("r_1", "r_3")
        val during = CopyOnWriteArrayList<String>()
        fake.beforeChanges = { cursor ->
            if (cursor == "r_1") runBlocking {
                during += ids("idx_albums").joinToString()
                during += "${long("SELECT rating FROM idx_songs WHERE id = 'so_1'")}"
            }
        }
        assertTrue(sync.run())
        assertEquals(listOf("c_4", null, "r_1", "r_1b"), fake.feedCursors().drop(4))
        assertEquals("old rows visible during the new snapshot, nothing after the reset applied, the op before it applied",
            listOf("al_1, al_2", "1"), during)
        assertSecondSnapshotApplied("r_3")
    }

    // ---- process death ----

    @Test(timeout = 30_000) fun aRunCancelledAfterPageKResumesAtCursorKAndEndsLikeAnUninterruptedRun() = runBlocking {
        scriptSnapshot()
        openStore("reference.db")
        assertTrue(sync().run())
        val reference = dump()
        fake.requests.clear()

        openStore()
        val arrived = CountDownLatch(1)
        fake.beforeChanges = { cursor -> if (cursor == "c_2") { arrived.countDown(); gate.await(20, TimeUnit.SECONDS) } }
        val job = launch(Dispatchers.IO) { sync().run() }
        assertTrue("the run reached page c_2", arrived.await(10, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertEquals("pages up to c_2 are stored", "c_2", state()?.cursor)
        fake.beforeChanges = {}
        gate.countDown()
        store.close()
        fake.requests.clear()

        openStore() // a new process: the same file, a new engine
        assertTrue(sync().run())
        assertEquals("resumes at the stored cursor", "c_2", fake.feedCursors().first())
        assertEquals(reference, dump())
    }

    @Test(timeout = 30_000) fun aDeathBetween410AndTheFirstSnapshotPageResumesAsAFreshSnapshot() = runBlocking {
        synced()
        fake.pages["c_4"] = { problem(410, "cursor_expired") }
        scriptSecondSnapshot("n_1", "n_3")
        val arrived = CountDownLatch(1)
        fake.beforeChanges = { cursor -> if (cursor == null) { arrived.countDown(); gate.await(20, TimeUnit.SECONDS) } }
        val job = launch(Dispatchers.IO) { sync().run() }
        assertTrue("the run asked for the new snapshot", arrived.await(10, TimeUnit.SECONDS))
        job.cancelAndJoin()
        fake.beforeChanges = {}
        gate.countDown()
        store.close()
        fake.requests.clear()

        openStore()
        assertTrue(sync().run())
        assertEquals(listOf(null, "n_1", "n_1b"), fake.feedCursors())
        assertSecondSnapshotApplied("n_3")
    }

    @Test(timeout = 20_000) fun aFailureInsideAPagesApplyRollsThePageBackAndKeepsTheCursor() = runBlocking {
        val sync = synced()
        // A write that fails inside the page's transaction, after another op of the same page was applied.
        store.use(Unit) { db ->
            db.useWriterConnection { c ->
                c.usePrepared("CREATE TRIGGER boom BEFORE INSERT ON idx_songs WHEN NEW.id = 'so_boom' BEGIN SELECT RAISE(ABORT, 'boom'); END") { it.step() }
            }
        }
        fake.pages["c_4"] = { page("changes", "c_5", false, album("al_1", name = "Changed", songCount = 3), song("so_boom", "al_1", 9)) }
        assertFalse(sync.run())
        assertTrue(sync.status.value is LibrarySync.Status.Failed)
        assertEquals("c_4", state()!!.cursor)
        assertEquals("rolled back", "Bright", text("SELECT name FROM idx_albums WHERE id = 'al_1'"))
        assertNull(text("SELECT id FROM idx_songs WHERE id = 'so_boom'"))
    }

    @Test(timeout = 20_000) fun aSongWithoutAlbumIdFailsThePageAndKeepsTheCursor() = runBlocking {
        val sync = synced()
        val orphan = song("so_orphan", "al_1", 9).replace("\"albumId\":\"al_1\",", "")
        fake.pages["c_4"] = { page("changes", "c_5", false, album("al_1", name = "Changed", songCount = 3), orphan) }
        assertFalse(sync.run())
        assertTrue(sync.status.value is LibrarySync.Status.Failed)
        assertEquals("c_4", state()!!.cursor)
        assertEquals("rolled back", "Bright", text("SELECT name FROM idx_albums WHERE id = 'al_1'"))
    }

    // ---- 304 ----

    @Test(timeout = 20_000) fun inPhaseChangesIfNoneMatchIsSentAndA304WritesNothing() = runBlocking {
        val sync = synced()
        val before = dump()
        val stateBefore = state()
        fake.pages["c_4"] = { notModified("\"c_4\"") }
        sync.run()
        assertTrue(sync.status.value !is LibrarySync.Status.Failed)
        val request = fake.feedRequests().last()
        assertEquals("c_4", request.requestUrl!!.queryParameter("cursor"))
        assertEquals("\"c_4\"", request.getHeader("If-None-Match"))
        assertEquals(before, dump())
        assertEquals(stateBefore, state())
    }

    /** Segno answers an empty `200` with the request's own cursor when its head is above every row. */
    @Test(timeout = 20_000) fun anEmptyPageWithTheSameCursorWritesNothingAndSkipsGetLibrary() = runBlocking {
        val sync = synced()
        val before = dump()
        val stateBefore = state()
        val libraryCalls = fake.log.count { it == "GET /api/v1/library" }
        fake.pages["c_4"] = { page("changes", "c_4", false) }
        assertTrue(sync.run())
        assertEquals(listOf("c_4"), fake.feedCursors().drop(4))
        assertEquals(before, dump())
        assertEquals(stateBefore, state())
        assertEquals("no GET /library", libraryCalls, fake.log.count { it == "GET /api/v1/library" })
    }

    /** §5.1: the sweep runs at the boundary, but `complete` waits for `changes` with `hasMore == false`. */
    @Test(timeout = 20_000) fun completeWaitsForTheLastChangesPageNotTheSnapshotBoundary() = runBlocking {
        scriptSnapshot()
        fake.pages["c_3"] = { page("changes", "c_3b", true, album("al_1", name = "Bright", songCount = 3, sortKey = "B627269676874")) }
        fake.pages["c_3b"] = { page("changes", "c_4", false, album("al_3", sortKey = "C63")) }
        openStore()
        val sync = sync()
        val seen = CopyOnWriteArrayList<String>()
        fake.beforeChanges = { cursor -> if (cursor == "c_3b") runBlocking { seen += "${state()?.phase} ${state()?.complete}" } }
        assertTrue(sync.run())
        assertEquals("after the first changes page (hasMore): swept, not complete", listOf("changes false"), seen)
        assertTrue(state()!!.complete)
        assertEquals(listOf("al_1", "al_2", "al_3"), ids("idx_albums"))
    }

    /** A `401` from the feed fails the run with `unauthorized` (the host ends the session on it). */
    @Test(timeout = 20_000) fun a401FromTheFeedFailsTheRunAsUnauthorizedAndKeepsTheIndex() = runBlocking {
        val sync = synced()
        val before = dump()
        fake.pages["c_4"] = { problem(401, "unauthorized") }
        assertFalse(sync.run())
        val error = (sync.status.value as LibrarySync.Status.Failed).error
        assertTrue((error as SegnoError.Problem).unauthorized)
        assertEquals(before, dump())
    }

    // ---- coalescing ----

    @Test(timeout = 20_000) fun triggersDuringARunCauseExactlyOneMoreRunNeverTwoAtOnce() = runBlocking {
        openStore()
        fake.pages[""] = { page("changes", "c_1", false, artist("ar_1")) }
        fake.pages["c_1"] = { page("changes", "c_1", false) }
        val firstArrived = CountDownLatch(1)
        val runs = AtomicInteger()
        fake.beforeChanges = { cursor ->
            runs.incrementAndGet()
            if (cursor == null) { firstArrived.countDown(); gate.await(20, TimeUnit.SECONDS) }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val sync = sync()
            sync.launchIn(scope)
            sync.trigger()
            assertTrue(firstArrived.await(10, TimeUnit.SECONDS))
            repeat(5) { sync.trigger() }
            gate.countDown()
            withTimeout(10_000) { while (runs.get() < 2) delay(10) }
            withTimeout(10_000) { sync.status.first { it == LibrarySync.Status.Idle } }
            delay(300) // a third run would have started by now
            assertEquals(listOf(null, "c_1"), fake.feedCursors())
            assertEquals(1, fake.maxConcurrentChanges.get())
        } finally { scope.cancel() }
    }

    // ---- name order and letters (§4.5, §5.4: `sortKey` and `letter` on Album and Artist, segno 208d41a) ----

    private suspend fun albumOrder() = rows("SELECT id FROM idx_albums ORDER BY sortKey IS NULL, sortKey, id") { it.getText(0) }
    private suspend fun albumLetterRuns() = rows(
        "SELECT letter, COUNT(*) FROM idx_albums WHERE letter IS NOT NULL GROUP BY letter ORDER BY MIN(sortKey)",
    ) { "${it.getText(0)}:${it.getLong(1)}" }

    @Test(timeout = 20_000) fun nameOrderAndLettersComeFromTheFeedObjectsWithoutFurtherRequests() = runBlocking {
        synced()
        assertEquals(listOf("al_2", "al_1"), albumOrder())
        assertEquals(listOf("ar_2", "ar_1"), rows("SELECT id FROM idx_artists ORDER BY sortKey IS NULL, sortKey, id") { it.getText(0) })
        assertEquals("A", text("SELECT letter FROM idx_albums WHERE id = 'al_2'"))
        assertEquals("B", text("SELECT letter FROM idx_albums WHERE id = 'al_1'"))
        assertEquals("N", text("SELECT letter FROM idx_artists WHERE id = 'ar_1'"))
        assertEquals(listOf("A:1", "B:1"), albumLetterRuns())
        assertTrue("GET /library after a caught-up run", fake.log.contains("GET /api/v1/library"))
        assertEquals("g_1", state()!!.generation)
        assertFalse("no list or letter requests", fake.log.any { it.startsWith("GET /api/v1/albums") || it.startsWith("GET /api/v1/artists") ||
            it.startsWith("GET /api/v1/letters") })
    }

    /** Bytewise on contract-shaped keys (§4.5: the letter, then lower-case hex): `#` first, ties by id, a missing key last. */
    @Test(timeout = 20_000) fun theOrderIsSortKeyThenIdBytewiseWithMissingKeysLast() = runBlocking {
        val sync = synced()
        fake.pages["c_4"] = { page("changes", "c_5", false, album("al_3", sortKey = "B627269676874"), album("al_0", sortKey = "B627269676874"),
            album("al_5", sortKey = "#3939", letter = "#"), album("al_4")) }
        assertTrue(sync.run())
        assertEquals(listOf("al_5", "al_2", "al_0", "al_1", "al_3", "al_4"), albumOrder())
        assertEquals(listOf("#:1", "A:1", "B:3"), albumLetterRuns())
        assertNull(text("SELECT sortKey FROM idx_albums WHERE id = 'al_4'"))
        assertNull(text("SELECT letter FROM idx_albums WHERE id = 'al_4'"))
    }

    @Test(timeout = 20_000) fun anAlbumWhoseSortKeyChangesInALaterUpsertMovesWithItsLetter() = runBlocking {
        val sync = synced()
        fake.pages["c_4"] = { page("changes", "c_5", false, album("al_1", name = "Abright", songCount = 3, sortKey = "A61627269676874", letter = "A")) }
        assertTrue(sync.run())
        assertEquals(listOf("al_1", "al_2"), albumOrder())
        assertEquals(listOf("A:2"), albumLetterRuns())
    }

    // ---- the stored artist order ----

    private suspend fun storeArtistOrderRow(artistId: String, position: Int, albumId: String) {
        var failure: Throwable? = null
        store.use(Unit) { db ->
            try {
                db.useWriterConnection { c ->
                    c.usePrepared("INSERT INTO idx_artist_albums(artistId, position, albumId, appearsOn, generation) VALUES (?, ?, ?, 0, 'g_1')") {
                        it.bindText(1, artistId); it.bindLong(2, position.toLong()); it.bindText(3, albumId); it.step()
                    }
                }
            } catch (e: Exception) { failure = e }
        }
        failure?.let { throw AssertionError("idx_artist_albums write failed", it) }
    }

    @Test(timeout = 20_000) fun theSweepDropsTheStoredArtistOrderOfAnArtistTheNewSnapshotLacks() = runBlocking {
        val sync = synced()
        storeArtistOrderRow("ar_1", 0, "al_1")
        storeArtistOrderRow("ar_2", 0, "al_2")
        storeArtistOrderRow("ar_2", 1, "al_1")
        fake.pages["c_4"] = { problem(410, "cursor_expired") }
        scriptSecondSnapshot("n_1", "n_3")
        assertTrue(sync.run())
        assertSecondSnapshotApplied("n_3")
        assertEquals("ar_2 is gone, so is its stored order; ar_1 keeps its own", listOf("ar_1 0 al_1"),
            rows("SELECT artistId, position, albumId FROM idx_artist_albums ORDER BY artistId, position") {
                "${it.getText(0)} ${it.getLong(1)} ${it.getText(2)}"
            })
    }
}
