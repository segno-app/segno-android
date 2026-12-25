package io.github.segno_app.core.segno

import androidx.room.Room
import androidx.room.useReaderConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.album
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.artist
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.conflict
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.json
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.page
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.playlistObject
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.playlistUpsert
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.problem
import io.github.segno_app.core.segno.FakeSegnoFeed.Companion.song
import io.github.segno_app.store.LibraryDatabase
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * ADR-014 §6: [IndexWrites] against a scripted Segno and a real `library.db`. The index is filled
 * the real way ([LibrarySync] from a §5.1 feed), then each write is checked on the wire and in the index (through
 * [IndexReader], and plain SQL for `version` and the join). Synthetic ids only.
 *
 * The library: ar_1; al_1 (rating 2) with so_1..so_3; pl_1 "Mix" version 3 = so_3, so_2, so_1, so_3 (comment
 * "synthetic"); pl_ro "Shared" version 1 = so_1, readOnly. This device is [ME].
 */
class IndexWritesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val fake = FakeSegnoFeed()
    private lateinit var store: LibraryStore
    private lateinit var reader: IndexReader
    private lateinit var writes: IndexWrites
    private val syncs = AtomicInteger()
    private val release = CountDownLatch(1)

    @After fun close() {
        release.countDown()
        if (::store.isInitialized) store.close()
        fake.close()
    }

    private fun build(path: String): LibraryDatabase =
        LibraryDatabase.open(Room.databaseBuilder<LibraryDatabase>(path), BundledSQLiteDriver(), Dispatchers.IO)

    @Before fun synced() = runBlocking {
        fake.pages[""] = { page("snapshot", "c_1", true, artist("ar_1"), album("al_1", songCount = 3, rating = 2),
            song("so_1", "al_1", 1), song("so_2", "al_1", 2), song("so_3", "al_1", 3)) }
        fake.pages["c_1"] = { page("snapshot", "c_2", true,
            playlistUpsert("pl_1", playlistObject("pl_1", name = "Mix", version = 3, songIds = listOf("so_3", "so_2", "so_1", "so_3"), comment = "synthetic")),
            playlistUpsert("pl_ro", playlistObject("pl_ro", name = "Shared", version = 1, songIds = listOf("so_1"), readOnly = true))) }
        fake.pages["c_2"] = { page("changes", "c_3", false) }
        store = LibraryStore(File(tmp.root, "library.db"), ::build)
        reader = IndexReader(store)
        assertTrue("the sync ends caught up", LibrarySync(fake.client(), store, 500).run())
        writes = IndexWrites(fake.client(), store, ME, requestSync = { syncs.incrementAndGet() })
        fake.requests.clear()
    }

    /**
     * BP-CONN-28: Segno's `userdata.updated` after an album start (no play count, `lastStartedAt`) moves the album into
     * Recently Played at once; a live play's event (no `lastStartedAt`) writes the play columns and keeps the start; an
     * unreadable time keeps it too (the feed stays the final word).
     */
    @Test(timeout = 20_000) fun aLiveAlbumStartMovesRecentlyPlayedAndAPlayKeepsIt() = runBlocking {
        assertTrue(reader.albums(IndexSort.RECENT).first().isEmpty())
        writes.applyUserdata("album", "al_1", 2, null, null, null, "2026-12-03T21:04:11.000Z")
        val recent = withTimeout(5_000) { reader.albums(IndexSort.RECENT).first { it.isNotEmpty() } }
        assertEquals(listOf("al_1"), recent.map { it.id })
        assertEquals("2026-12-03T21:04:11Z", recent.single().played)
        suspend fun started() = reader.albums(IndexSort.RECENT).first().single()
        writes.applyUserdata("album", "al_1", 2, null, 5, "2026-12-03T21:10:00.000Z")
        assertEquals("a play keeps the start", "2026-12-03T21:04:11Z", started().played)
        assertEquals(5, started().playCount)
        writes.applyUserdata("album", "al_1", 2, null, null, null, "not a time")
        assertEquals("unreadable: kept", "2026-12-03T21:04:11Z", started().played)
    }

    /**
     * BP-CONN-28 `resume.updated` / `resume.deleted`: the point goes into the index in place (Continue Listening and
     * Recently Played's pie follow); an older replayed point never overwrites a newer one; a playlist point is not kept.
     */
    @Test(timeout = 20_000) fun liveResumePointsUpdateInPlaceAndAreDeleted() = runBlocking {
        writes.applyUserdata("album", "al_1", 2, null, null, null, "2026-12-03T21:04:11.000Z")
        writes.applyResume(ResumePoint("album", "al_1", "so_2", 1, 61_000, 240_000, "2026-12-03T21:05:00.000Z"))
        suspend fun home() = reader.home().first()
        assertEquals(listOf("so_2"), home().continueListening.map { it.resumeSongId })
        val tile = home().recentlyPlayed.single()
        assertEquals(io.github.segno_app.core.model.AlbumProgress.UNFINISHED, tile.progress)
        assertEquals(io.github.segno_app.core.model.AlbumResume("so_2", 1, 61_000, 240_000), tile.resume)
        writes.applyResume(ResumePoint("album", "al_1", "so_3", 2, 0, 240_000, "2026-12-03T21:09:00.000Z"))
        assertEquals("moved in place", listOf(2), home().continueListening.map { it.index })
        writes.applyResume(ResumePoint("album", "al_1", "so_1", 0, 0, 240_000, "2026-12-03T21:01:00.000Z"))
        assertEquals("an older replay is ignored", listOf("so_3"), home().continueListening.map { it.resumeSongId })
        writes.applyResume(ResumePoint("playlist", "pl_1", "so_1", 0))
        assertEquals(1, home().continueListening.size)
        writes.deleteResume("album", "al_1")
        assertTrue(home().continueListening.isEmpty())
        assertNull("a finished album has no progress from the index", home().recentlyPlayed.single().progress)
    }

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

    private suspend fun rating(albumId: String) = reader.album(albumId).first()!!.album.userRating
    private suspend fun version(playlistId: String) =
        rows("SELECT version FROM idx_playlists WHERE id = ?", playlistId) { it.getLong(0) }.singleOrNull()
    private suspend fun name(playlistId: String) = reader.playlist(playlistId).first()?.playlist?.name
    private suspend fun join(playlistId: String) =
        rows("SELECT songId FROM idx_playlist_songs WHERE playlistId = ? ORDER BY position", playlistId) { it.getText(0) }

    // ---- the wire ----

    private fun writeRequests(): List<RecordedRequest> = fake.requests.filter { it.method != "GET" }
    private fun only(method: String, path: String): RecordedRequest =
        writeRequests().single { it.method == method && it.requestUrl!!.encodedPath == path }
    private fun songIds(request: RecordedRequest): List<String> =
        Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject["songIds"]!!.jsonArray.map { it.jsonPrimitive.content }
    /** Answers [answer] to [method] on [path]; any other method there is a 405 (a write that went out wrong). */
    private fun route(path: String, method: String, answer: (RecordedRequest) -> MockResponse) {
        fake.routes[path] = { if (it.method == method) answer(it) else problem(405, "invalid_request") }
    }

    // ---- ratings (§5.5) ----

    @Test(timeout = 20_000) fun theNewRatingIsInTheIndexBeforeTheServerAnswers() = runBlocking {
        val arrived = CountDownLatch(1)
        route("/api/v1/albums/al_1/rating", "PUT") { arrived.countDown(); release.await(10, TimeUnit.SECONDS); json("""{"rating":5}""") }
        val write = async(Dispatchers.IO) { writes.rateAlbum("al_1", 5) }
        assertTrue("the call goes out", arrived.await(10, TimeUnit.SECONDS))
        assertEquals("optimistic: the list and album page redraw from the index", 5, withTimeout(5_000) { rating("al_1") })
        release.countDown()
        assertEquals(5, write.await())
        assertEquals(5, rating("al_1"))
    }

    @Test(timeout = 20_000) fun aFailedRatingPutsThePreviousValueBack() = runBlocking {
        route("/api/v1/albums/al_1/rating", "PUT") { problem(503, "unavailable") }
        try {
            writes.rateAlbum("al_1", 5)
            fail("the failure reaches the caller (today's error)")
        } catch (e: SegnoError.Problem) {
            assertEquals(503, e.status)
        }
        assertEquals(2, rating("al_1"))
        assertEquals("nothing to sync after a failed write", 0, syncs.get())
    }

    @Test(timeout = 20_000) fun theServersRatingIsStoredAndASyncRequested() = runBlocking {
        route("/api/v1/albums/al_1/rating", "PUT") { json("""{"rating":4}""") }
        assertEquals(4, writes.rateAlbum("al_1", 5))
        assertEquals("the server's value wins over the one sent", 4, rating("al_1"))
        assertEquals(1, syncs.get())
        assertEquals("""{"rating":5}""", only("PUT", "/api/v1/albums/al_1/rating").body.readUtf8().replace(" ", ""))
    }

    // ---- playlists (§5.3) ----

    @Test(timeout = 20_000) fun aRenameIsAPatchWithTheIndexVersionAndKeepsTheList() = runBlocking {
        route("/api/v1/playlists/pl_1", "PATCH") { json(playlistObject("pl_1", name = "Night", version = 4, songCount = 4, updatedBy = ME)) }
        assertEquals(PlaylistWrite.Done("pl_1"), writes.renamePlaylist("pl_1", "Night"))
        assertEquals("\"3\"", only("PATCH", "/api/v1/playlists/pl_1").getHeader("If-Match"))
        assertEquals("Night", name("pl_1"))
        assertEquals(4L, version("pl_1"))
        assertEquals("the answer has no songIds: the stored list stays", listOf("so_3", "so_2", "so_1", "so_3"), join("pl_1"))
        assertEquals(1, syncs.get())
    }

    @Test(timeout = 20_000) fun aRemoveIsAPutOfTheStoredListMinusThatOccurrence() = runBlocking {
        route("/api/v1/playlists/pl_1", "PUT") { json(playlistObject("pl_1", name = "Mix", version = 4, songCount = 3, updatedBy = ME)) }
        // The second so_3 (position 3); the first one stays.
        assertEquals(PlaylistWrite.Done("pl_1"), writes.removeFromPlaylist("pl_1", 3))
        val request = only("PUT", "/api/v1/playlists/pl_1")
        assertEquals("\"3\"", request.getHeader("If-Match"))
        assertEquals(listOf("so_3", "so_2", "so_1"), songIds(request))
        val sent = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
        assertEquals("the PUT keeps the stored name", "Mix", sent["name"]!!.jsonPrimitive.content)
        assertEquals("and comment", "synthetic", sent["comment"]!!.jsonPrimitive.content)
        assertEquals("the list sent is the index's list", listOf("so_3", "so_2", "so_1"), join("pl_1"))
        assertEquals(4L, version("pl_1"))
        assertEquals(listOf("so_3", "so_2", "so_1"), reader.playlist("pl_1").first()!!.songs.map { it.id })
        assertEquals(1, syncs.get())
    }

    @Test(timeout = 20_000) fun aDeleteCarriesTheIndexVersionAndRemovesTheRowAndItsSongs() = runBlocking {
        route("/api/v1/playlists/pl_1", "DELETE") { MockResponse().setResponseCode(204) }
        assertEquals(PlaylistWrite.Done("pl_1"), writes.deletePlaylist("pl_1"))
        assertEquals("\"3\"", only("DELETE", "/api/v1/playlists/pl_1").getHeader("If-Match"))
        assertNull(version("pl_1"))
        assertEquals(emptyList<String>(), join("pl_1"))
        assertNull(reader.playlist("pl_1").first())
        assertEquals(listOf("pl_ro"), reader.playlists().first().map { it.id })
        assertEquals(1, syncs.get())
    }

    @Test(timeout = 20_000) fun anAppendSendsNoIfMatchAndKeepsTheStoredSongs() = runBlocking {
        route("/api/v1/playlists/pl_1/songs", "POST") { json(playlistObject("pl_1", name = "Mix", version = 4, songCount = 5, updatedBy = ME)) }
        assertEquals(PlaylistWrite.Done("pl_1"), writes.addToPlaylist("pl_1", listOf("so_2"), "key-1"))
        val request = only("POST", "/api/v1/playlists/pl_1/songs")
        assertNull("append commutes (§5.3)", request.getHeader("If-Match"))
        assertEquals(listOf("so_2"), songIds(request))
        assertEquals(4L, version("pl_1"))
        assertEquals("the answer has no songIds: the sent ids go after the stored list", listOf("so_3", "so_2", "so_1", "so_3", "so_2"), join("pl_1"))
        assertEquals(1, syncs.get())
    }

    @Test(timeout = 20_000) fun anAppendWhoseVersionTheFeedAlreadyBroughtAddsNothingTwice() = runBlocking {
        val answers = AtomicInteger()
        route("/api/v1/playlists/pl_1/songs", "POST") {
            val version = 4L + answers.getAndIncrement()
            json(playlistObject("pl_1", name = "Mix", version = version, songCount = version.toInt() + 1, updatedBy = ME))
        }
        writes.addToPlaylist("pl_1", listOf("so_2"), "key-2")
        // The sync the first add asked for lands v5 (both adds) before the second add's answer is written.
        val v5 = listOf("so_3", "so_2", "so_1", "so_3", "so_2", "so_1")
        store.transact { db ->
            LibrarySync.putPlaylist(db.index(), Json.parseToJsonElement(playlistObject("pl_1", name = "Mix", version = 5, songIds = v5, updatedBy = ME)).jsonObject, 0, v5)
        }
        assertEquals(PlaylistWrite.Done("pl_1"), writes.addToPlaylist("pl_1", listOf("so_1"), "key-3"))
        assertEquals("the index already holds v5: the answer is not laid on top", v5, join("pl_1"))
        assertEquals(5L, version("pl_1"))
    }

    @Test(timeout = 20_000) fun anAppendTriedAgainWithItsKeyKeepsTheSongsOnce() = runBlocking {
        val attempts = AtomicInteger()
        // Segno took the first append (v4), its answer was lost; the same key gets that answer again (§2.8).
        route("/api/v1/playlists/pl_1/songs", "POST") {
            if (attempts.incrementAndGet() == 1) problem(503, "unavailable")
            else json(playlistObject("pl_1", name = "Mix", version = 4, songCount = 5, updatedBy = ME))
        }
        val failure = runCatching { writes.addToPlaylist("pl_1", listOf("so_2"), "key-1") }.exceptionOrNull()
        assertEquals(503, (failure as SegnoError.Problem).status)
        // The feed brings the append before the user taps again.
        val v4 = listOf("so_3", "so_2", "so_1", "so_3", "so_2")
        store.transact { db ->
            LibrarySync.putPlaylist(db.index(), Json.parseToJsonElement(playlistObject("pl_1", name = "Mix", version = 4, songIds = v4, updatedBy = ME)).jsonObject, 0, v4)
        }
        assertEquals(PlaylistWrite.Done("pl_1"), writes.addToPlaylist("pl_1", listOf("so_2"), "key-1"))
        assertEquals(v4, join("pl_1"))
        val posts = writeRequests().filter { it.requestUrl!!.encodedPath == "/api/v1/playlists/pl_1/songs" }
        assertEquals(listOf("key-1", "key-1"), posts.map { it.getHeader("Idempotency-Key") })
    }

    @Test(timeout = 20_000) fun anAppendAnswerDoesNotBringADeletedPlaylistBack() = runBlocking {
        route("/api/v1/playlists/pl_1/songs", "POST") { json(playlistObject("pl_1", name = "Mix", version = 4, songCount = 5, updatedBy = ME)) }
        store.transact { db -> db.index().deletePlaylist("pl_1"); db.index().deletePlaylistSongs("pl_1") }
        writes.addToPlaylist("pl_1", listOf("so_2"), "key-1")
        assertNull(version("pl_1"))
        assertEquals(emptyList<String>(), join("pl_1"))
    }

    @Test(timeout = 20_000) fun aReplayedOwnConflictIsSuccess() = runBlocking {
        // §2.8: the first PUT went through but its answer was lost; the replay's If-Match "3" is consumed.
        route("/api/v1/playlists/pl_1", "PUT") {
            conflict(playlistObject("pl_1", name = "Mix", version = 4, songIds = listOf("so_3", "so_2", "so_1"), updatedBy = ME))
        }
        assertEquals(PlaylistWrite.Done("pl_1"), writes.removeFromPlaylist("pl_1", 3))
        assertEquals(4L, version("pl_1"))
        assertEquals(listOf("so_3", "so_2", "so_1"), join("pl_1"))
        assertEquals("no automatic re-apply", 1, writeRequests().size)
    }

    @Test(timeout = 20_000) fun anOwnConflictWhoseCurrentLacksTheRenameIsAConflict() = runBlocking {
        // §5.3: a scan took our v3 to v4 without changing updatedBy; the rename never happened.
        route("/api/v1/playlists/pl_1", "PATCH") {
            conflict(playlistObject("pl_1", name = "Mix", version = 4, songIds = listOf("so_3", "so_2", "so_1"), updatedBy = ME))
        }
        assertEquals(PlaylistWrite.Conflict, writes.renamePlaylist("pl_1", "Night"))
        assertEquals("Mix", name("pl_1"))
        assertEquals(4L, version("pl_1"))
        assertEquals(listOf("so_3", "so_2", "so_1"), join("pl_1"))
    }

    @Test(timeout = 20_000) fun anOwnConflictWhoseCurrentLacksTheRemoveIsAConflict() = runBlocking {
        route("/api/v1/playlists/pl_1", "PUT") {
            conflict(playlistObject("pl_1", name = "Mix", version = 4, songIds = listOf("so_3", "so_1", "so_3"), updatedBy = ME))
        }
        assertEquals(PlaylistWrite.Conflict, writes.removeFromPlaylist("pl_1", 3))
        assertEquals(listOf("so_3", "so_1", "so_3"), join("pl_1"))
    }

    @Test(timeout = 20_000) fun anOwnConflictOnADeleteIsAConflictAndThePlaylistStays() = runBlocking {
        // A replayed delete answers 404; a 409 means the playlist is still on the server.
        route("/api/v1/playlists/pl_1", "DELETE") {
            conflict(playlistObject("pl_1", name = "Mix", version = 4, songIds = listOf("so_3", "so_2"), updatedBy = ME))
        }
        assertEquals(PlaylistWrite.Conflict, writes.deletePlaylist("pl_1"))
        assertEquals(4L, version("pl_1"))
        assertEquals(listOf("so_3", "so_2"), join("pl_1"))
        assertEquals(listOf("pl_1", "pl_ro"), reader.playlists().first().map { it.id }.sorted())
    }

    @Test(timeout = 20_000) fun a404OnADeleteIsSuccess() = runBlocking {
        // A replayed delete whose first try went through.
        route("/api/v1/playlists/pl_1", "DELETE") { problem(404, "not_found") }
        assertEquals(PlaylistWrite.Done("pl_1"), writes.deletePlaylist("pl_1"))
        assertNull(version("pl_1"))
        assertEquals(emptyList<String>(), join("pl_1"))
        assertEquals(1, syncs.get())
    }

    @Test(timeout = 20_000) fun aForeignConflictWritesCurrentAndSurfacesTheError() = runBlocking {
        route("/api/v1/playlists/pl_1", "PATCH") {
            conflict(playlistObject("pl_1", name = "Theirs", version = 5, songIds = listOf("so_1"), updatedBy = "dev-other"))
        }
        assertEquals(PlaylistWrite.Conflict, writes.renamePlaylist("pl_1", "Night"))
        assertEquals("Theirs", name("pl_1"))
        assertEquals(5L, version("pl_1"))
        assertEquals(listOf("so_1"), join("pl_1"))
        assertEquals("no automatic re-apply", 1, writeRequests().size)
    }

    @Test(timeout = 20_000) fun anOwnConflictAtAnotherVersionIsForeign() = runBlocking {
        // Written by this device, but not the version this write would have made (3 + 1): a later write of ours elsewhere.
        route("/api/v1/playlists/pl_1", "PUT") {
            conflict(playlistObject("pl_1", name = "Mix", version = 6, songIds = listOf("so_2"), updatedBy = ME))
        }
        assertEquals(PlaylistWrite.Conflict, writes.removeFromPlaylist("pl_1", 0))
        assertEquals(6L, version("pl_1"))
        assertEquals(listOf("so_2"), join("pl_1"))
    }

    @Test(timeout = 20_000) fun a412IsAConflictToo() = runBlocking {
        route("/api/v1/playlists/pl_1", "DELETE") {
            conflict(playlistObject("pl_1", name = "Mix", version = 4, songIds = listOf("so_3"), updatedBy = "dev-other"), status = 412)
        }
        assertEquals(PlaylistWrite.Conflict, writes.deletePlaylist("pl_1"))
        assertEquals("a foreign conflict keeps the playlist, at the server's version", 4L, version("pl_1"))
        assertEquals(listOf("so_3"), join("pl_1"))
    }

    @Test(timeout = 20_000) fun aCreateReusesItsIdempotencyKeyOnARetry() = runBlocking {
        val attempts = AtomicInteger()
        route("/api/v1/playlists", "POST") {
            if (attempts.incrementAndGet() == 1) problem(503, "unavailable")
            else json(playlistObject("pl_new", name = "Evening", version = 1, songCount = 2, updatedBy = ME)).setResponseCode(201)
        }
        val key = "6a1f0c3e-0000-4000-8000-000000000001"
        try {
            writes.createPlaylist("Evening", listOf("so_1", "so_2"), key)
            fail("the first attempt fails")
        } catch (e: SegnoError.Problem) {
            assertEquals(503, e.status)
        }
        assertNull("nothing in the index after the failure", version("pl_new"))
        assertEquals(PlaylistWrite.Done("pl_new"), writes.createPlaylist("Evening", listOf("so_1", "so_2"), key))
        val posts = writeRequests().filter { it.requestUrl!!.encodedPath == "/api/v1/playlists" }
        assertEquals(2, posts.size)
        assertEquals(listOf(key, key), posts.map { it.getHeader("Idempotency-Key") })
        assertEquals(listOf(listOf("so_1", "so_2"), listOf("so_1", "so_2")), posts.map(::songIds))
        assertEquals(1L, version("pl_new"))
        assertEquals("Evening", name("pl_new"))
        assertEquals(1, syncs.get())
    }

    @Test(timeout = 20_000) fun aReadOnlyPlaylistReadsAsReadOnly() = runBlocking {
        val playlists = reader.playlists().first().associateBy { it.id }
        assertTrue(playlists.getValue("pl_ro").readOnly)
        assertFalse(playlists.getValue("pl_1").readOnly)
        assertTrue(reader.playlist("pl_ro").first()!!.playlist.readOnly)
    }

    private companion object {
        /** This install's device id (synthetic). */
        const val ME = "0d3c0000-0000-4000-8000-00000000c0da"
    }
}
