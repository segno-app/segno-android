package io.github.segno_app.android

import android.content.ComponentName
import android.content.Intent
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.cache.KeptItem
import io.github.segno_app.core.cache.KeptTrack
import io.github.segno_app.core.cache.SongFormat
import io.github.segno_app.core.cache.TrackKey
import io.github.segno_app.core.cache.TrackMeta
import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.Playlist
import io.github.segno_app.core.testing.FakeSegnoServer
import io.github.segno_app.core.testing.SyntheticLibrary
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * AA-5 regression: the car's subscribed lists follow the
 * source. A "Complete albums only" change, a kept item while served from the phone and every index<->phone switch (the
 * server's reachability, ADR-014 §5) tell the host to reload them (`onChildrenChanged`), and the reload answers from the
 * right source: offline the phone's albums (Home's Newest shelf) and its playlists, at once; online again the full lists
 * from the index. No system setting is changed: the on-device fake server stops answering. Library: 60 "A…" + 50 "B…"
 * generated albums + album-1/album-2 = 112.
 */
@UnstableApi
class Aa5BrowseSwitchDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    private var browser: MediaBrowser? = null
    private val changed = CopyOnWriteArrayList<String>()

    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
    private fun <T> Future<T>.await(): T = get(30, TimeUnit.SECONDS)
    private fun eventually(what: String, ms: Long = 30_000, check: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + ms
        var tries = 0
        while (!check()) {
            assertTrue("Timed out: $what", android.os.SystemClock.elapsedRealtime() < deadline && ++tries < 3_000)
            Thread.sleep(25)
        }
    }
    private fun log(line: String) { android.util.Log.i("AA5", line) }

    @Before fun setup() {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS").close()
        runBlocking { app.sessions.signOut() }
        val listener = object : MediaBrowser.Listener {
            override fun onChildrenChanged(browser: MediaBrowser, parentId: String, itemCount: Int, params: LibraryParams?) {
                changed += "$parentId:$itemCount"
            }
        }
        browser = main {
            MediaBrowser.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java)))
                .setListener(listener).buildAsync()
        }.await()
    }

    @After fun teardown() {
        main { browser?.let { it.clearMediaItems(); it.release() } }
        browser = null
        app.settings.setCompleteAlbumsOnly(false)
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    private fun result(parent: String) = main { browser!!.getChildren(parent, 0, 200, null) }.await()
    private fun children(parent: String): List<MediaItem> {
        val result = result(parent)
        assertEquals("children of $parent", LibraryResult.RESULT_SUCCESS, result.resultCode)
        return result.value!!
    }
    private fun ids(parent: String) = children(parent).map { it.mediaId }
    private fun rows(parent: String) = children(parent).map { "${it.mediaId}=${it.mediaMetadata.subtitle}" }

    private fun signInWithTrackOne(server: FakeSegnoServer) {
        assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", server.password) })
        assertTrue(app.sessions.state.value is SessionState.Connected)
        eventually("offline library") { app.offlineLibrary.value != null }
        val track = SyntheticLibrary.albums[0].tracks[0]
        val write = checkNotNull(app.offlineLibrary.value!!.cache.begin(TrackKey(track.id, StreamFormat.RAW)))
        write.use {
            it.output.write(track.bytes())
            // With the index's contentHash, as read-ahead stores it; else the reconcile evicts the copy.
            assertTrue(it.commit("audio/flac", SongFormat("flac"), TrackMeta(track.title, "Synthetic Artist", "Continuous Signal", "album-1", "album-1", 2, 1, 1),
                contentHash = server.segnoMedia.contentHash(track)))
        }
        runBlocking { app.offlineLibrary.value!!.maintain() }
        eventually("album-1 in the catalogue") {
            indexHasAlbum(app, "album-1")
        }
    }

    private fun keepPlaylist() {
        val tracks = listOf(
            KeptTrack("track-1", meta = TrackMeta("Signal One", "Synthetic Artist", "Continuous Signal", "album-1", "album-1", 2, 1, 1)),
            KeptTrack("track-3", meta = TrackMeta("Colour One", "Synthetic Artist", "Colour Study", "album-2", "album-2", 2, 1, 1)))
        val runs = app.phoneRuns.value
        runBlocking { app.offlineLibrary.value!!.add(KeptItem("playlist/playlist-1", tracks, "Synthetic mix")) }
        eventually("a catalogue run with the kept playlist") {
            app.phoneRuns.value > runs && indexHasPlaylist(app, "playlist-1")
        }
    }

    private fun library(server: FakeSegnoServer) {
        val generated = (1..60).map { Album("gen-a-$it", "A Album %03d".format(it), artist = "Gen Artist", artistId = "gen-artist", songCount = 1) } +
            (1..50).map { Album("gen-b-$it", "B Album %03d".format(it), artist = "Gen Artist", artistId = "gen-artist", songCount = 1) }
        val synthetic = listOf(
            Album("album-1", "Continuous Signal", artist = "Synthetic Artist", artistId = "artist-1", coverId = "album-1", songCount = 2),
            Album("album-2", "Colour Study", artist = "Synthetic Artist", artistId = "artist-1", coverId = "album-2", songCount = 1))
        server.albumList = (generated + synthetic).sortedBy { it.name.lowercase() }
        server.playlistList = listOf(Playlist("playlist-1", "Synthetic mix", 2, coverArt = "album-1"),
            Playlist("playlist-2", "Second mix", 5), Playlist("playlist-3", "Third mix", 7))
        server.listsInIndex = true
    }

    private val subscribed = listOf("root", "home/newest", "playlists")

    /** Every subscribed list was told to reload (with a children count, not the sign-out 0). */
    private fun awaitReload(what: String) {
        // 20 s: a source switch within 10 s of the previous one arrives as the trailing reload (CarReloads.SWITCH_GAP_MS).
        eventually("onChildrenChanged for every subscribed list $what: $changed", ms = 20_000) {
            changed.filter { !it.endsWith(":0") }.map { it.substringBefore(':') }.toSet().containsAll(subscribed)
        }
        log("onChildrenChanged $what: $changed")
        changed.clear()
    }

    /** No reload arrives on its own (catalogue runs online don't reload the car): what follows is the next change's. */
    private fun assertQuiet(what: String) {
        changed.clear()
        Thread.sleep(1_500)
        assertTrue("no reload $what: $changed", changed.isEmpty())
    }

    @Test(timeout = 300_000) fun carListsFollowTheSource() {
        FakeSegnoServer().use { server ->
            try {
                library(server)
                signInWithTrackOne(server)
                for (parent in subscribed)
                    assertEquals(LibraryResult.RESULT_SUCCESS, main { browser!!.subscribe(parent, null) }.await().resultCode)

                assertEquals(112, ids("home/newest").size)
                assertEquals(3, ids("playlists").size)

                // "Complete albums only" changes the phone's lists: the car reloads; nothing else does meanwhile.
                assertQuiet("online after sign-in")
                app.settings.setCompleteAlbumsOnly(true)
                awaitReload("after Complete albums only ON")
                assertQuiet("after the ON reload")
                app.settings.setCompleteAlbumsOnly(false)
                awaitReload("after Complete albums only OFF")

                // --- Offline: the server stops answering and the app knows it (the car switches by reachability;
                // browsing asks the server nothing).
                serverDown(app, server)
                awaitReload("on the index->phone switch")
                // playlist-1 has track-1 here, so it shows before it is kept.
                assertEquals(listOf("playlist/playlist-1"), ids("playlists"))
                // The host's reload of the shelf, well inside the 60 s index TTL: the phone's albums, not the index's.
                // (album-1 has a song on the phone; album-2 may join through the kept playlist's track-3 below.)
                val offlineAlbums = ids("home/newest")
                log("offline albums: $offlineAlbums")
                assertTrue("the phone's flat list: $offlineAlbums", "album/album-1" in offlineAlbums &&
                    offlineAlbums.all { it in setOf("album/album-1", "album/album-2") })
                // A kept item while the car is served from the phone: the car reloads and sees it.
                keepPlaylist()
                awaitReload("after a kept playlist on the phone")
                assertEquals(listOf("playlist/playlist-1"), ids("playlists"))

                // --- Back online: the car switches back to the index and reloads the full lists.
                serverUp(app, server)
                awaitReload("on the phone->index switch")
                assertEquals(listOf("playlist/playlist-1", "playlist/playlist-2", "playlist/playlist-3"), ids("playlists").sorted())
                assertEquals(112, ids("home/newest").size)
            } finally {
                runBlocking { app.sessions.signOut() }
            }
        }
    }
}
