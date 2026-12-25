package io.github.segno_app.android

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.core.cache.SongFormat
import io.github.segno_app.core.cache.TrackKey
import io.github.segno_app.core.cache.TrackMeta
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.library.LibraryStore
import io.github.segno_app.core.library.OfflineCatalogue
import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.testing.FakeSegnoServer
import io.github.segno_app.core.testing.SyntheticLibrary
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.logging.Level
import java.util.logging.Logger

/**
 * OF-1a (ADR-014 §5) on the device (platform SQLite, AndroidSQLiteDriver, the real app wiring), on the on-device fake
 * server: the offline catalogue is the Segno index (synced after sign-in) plus the music cache (ADR-014 §5).
 *
 * Two instrumentation runs in this order on one install (each `am instrument` is a fresh app process, so
 * [afterProcessDeath] runs after a real process death):
 * - [prepare] signs in to a fake server on a fixed port, puts one track in the music cache the way read-ahead does, and
 *   waits until the index in `library.db` is complete with its album, song and artist and the offline catalogue shows
 *   the album as "1 of N"; it stays signed in and notes the account key for the second run.
 * - [afterProcessDeath] opens the same account's `library.db` before signing in and finds the same offline album;
 *   signed in again, the sync resumes from the stored cursor (no new snapshot). It signs out at the end.
 * [damagedDatabaseRebuildsAndKeepsMusic] runs on its own: garbage in place of `library.db` gives a fresh database and
 * leaves the music file next door alone. `tools/common/run_instrumentation.py` (and so `run_suite.py`) runs the class this
 * way: [prepare] alone, then the other two in a second `am instrument` on the same install (`PROCESS_RUNS`).
 */
class Of1aCatalogueDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    /** The signed-in account's key (the file path of its `library.db`), kept for the run after the process death. */
    private val keyFile get() = File(context.filesDir, "of1a-account-key")

    private fun eventually(timeoutMs: Long = 45_000, what: String, check: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) { if (check()) return; Thread.sleep(200) }
        fail("Timed out: $what")
    }

    private fun signIn(server: FakeSegnoServer) {
        Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = Level.OFF
        assertEquals(null, runBlocking { app.sessions.login(server.baseUrl, "synthetic", server.password) })
        eventually(what = "offline library") { app.offlineLibrary.value != null && app.trackCache != null }
    }

    private val album = SyntheticLibrary.albums[0]

    /** The offline catalogue (index + cache) shows album-1 with track-1 on the phone: "1 of N". */
    private fun albumOnThePhone(store: LibraryStore): Boolean = runBlocking {
        val here = store.use(emptySet<String>()) { db -> db.cache().trackIds().toSet() }
        OfflineCatalogue(store).shelf(here).counts["album-1"] == OfflineCatalogue.Count(1, album.tracks.size)
    }

    @Test(timeout = 180_000) fun prepare() {
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        keyFile.delete()
        FakeSegnoServer(fixedPort = PORT).use { server ->
            signIn(server)
            val key = (app.sessions.state.value as SessionState.Connected).session.accountKey
            val cache = app.trackCache!!
            val track = SyntheticLibrary.albums[0].tracks[0]
            // What read-ahead does: write the file, commit with the song's metadata and hash.
            val write = checkNotNull(cache.begin(TrackKey(track.id, StreamFormat.RAW)))
            write.use {
                it.output.write(track.bytes())
                // With the index's contentHash, as read-ahead stores it; else the reconcile evicts it.
                assertTrue(it.commit("audio/flac", SongFormat("flac"), TrackMeta(track.title, "Synthetic Artist", "Continuous Signal", "album-1", "album-1", 2, 1, 1),
                    contentHash = server.segnoMedia.contentHash(track)))
            }
            runBlocking { app.offlineLibrary.value!!.maintain() }
            val store = checkNotNull(app.library)
            eventually(what = "album-1 on the phone, from the index") { albumOnThePhone(store) }
            runBlocking {
                store.use(Unit) { db ->
                    val index = db.index()
                    assertNotNull(index.song(track.id))
                    assertEquals("album-1", index.songsOfAlbumsHere().first { it.songId == track.id }.albumId)
                    assertEquals(listOf("artist-1"), index.songArtistsHere().filter { it.songId == track.id }.map { it.artistId })
                    assertNotNull(index.artistTile("artist-1"))
                    assertNotNull("the cover key comes with the album", index.albumTiles(listOf("album-1")).single().coverId)
                }
            }
            assertTrue(File(context.applicationInfo.dataDir, "no_backup/library/$key/library.db").isFile)
            keyFile.writeText(key)
        }
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    @Test(timeout = 180_000) fun afterProcessDeath() {
        try {
            // A fresh process: nothing signed in yet, the store comes straight from the file.
            assertTrue("run prepare first", keyFile.isFile)
            val store = app.libraryStore(keyFile.readText())
            assertTrue("the offline album before any sign-in", albumOnThePhone(store))
            val feed = Collections.synchronizedList(mutableListOf<String?>())
            FakeSegnoServer(fixedPort = PORT).use { server ->
                server.beforeRequest = { url -> if (url.encodedPath.endsWith("library/changes")) feed += url.queryParameter("cursor") }
                val runs = app.phoneRuns.value
                signIn(server)
                runBlocking { app.offlineLibrary.value!!.maintain() }
                eventually(what = "a sync and a phone pass after sign-in") { feed.isNotEmpty() && app.phoneRuns.value > runs }
                assertTrue(app.library === store)
                assertTrue(albumOnThePhone(store))
                assertFalse("no new snapshot after a process death: $feed", null in feed)
            }
        } finally {
            context.stopService(Intent(context, PlaybackService::class.java))
            runBlocking { app.sessions.signOut() }
            keyFile.delete()
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
        }
    }

    @Test(timeout = 60_000) fun damagedDatabaseRebuildsAndKeepsMusic() {
        val root = File(context.applicationInfo.dataDir, "no_backup")
        val music = File(root, "music/of1a-damage/abc.orig").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(4096) { 3 }) }
        val file = File(root, "library/of1a-damage/library.db").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(16_384) { (it * 7).toByte() }) }
        val store = app.newLibraryStore("of1a-damage")
        try {
            // A waveform is the probe row (the colour tables went in v7).
            runBlocking { store.use(Unit) { it.waveforms().upsert(io.github.segno_app.store.WaveformRow("so_probe", byteArrayOf(1, 2), 7)) } }
            assertEquals(7L, runBlocking { store.use(null) { db -> db.waveforms().dates().singleOrNull { it.songId == "so_probe" }?.datedAt } })
            assertTrue(file.isFile)
            assertTrue(music.isFile)
            assertEquals(4096L, music.length())
        } finally {
            store.close()
            File(root, "library/of1a-damage").deleteRecursively()
            File(root, "music/of1a-damage").deleteRecursively()
        }
    }

    private companion object {
        const val PORT = 38431
    }
}
