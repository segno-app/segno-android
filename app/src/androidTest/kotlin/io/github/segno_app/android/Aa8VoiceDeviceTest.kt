package io.github.segno_app.android

import android.content.ComponentName
import android.content.Intent
import android.media.session.MediaController as FrameworkController
import android.media.session.MediaSession as FrameworkSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.session.legacy.MediaBrowserCompat as LegacyBrowser
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.core.cache.SongFormat
import io.github.segno_app.core.cache.TrackKey
import io.github.segno_app.core.cache.TrackMeta
import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.Song
import io.github.segno_app.core.testing.FakeSegnoServer
import io.github.segno_app.core.testing.SyntheticLibrary
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * AA-8: "play music on Segno" always plays or tells the car why (cases V1, V2 and V4; the empty and generic
 * requests that start the Liked station are Aa3StartQueueDeviceTest's and PlayMusicTest's). The client is the one Android Auto uses: MediaBrowserCompat plus the framework MediaController's
 * playFromSearch. Fake server, synthetic data only; no system setting is changed ("offline" = the fake server answers
 * 503 or hangs).
 */
@UnstableApi
class Aa8VoiceDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    private val sessions get() = app.sessions
    private val queueDir get() = java.io.File(context.noBackupFilesDir, "queue")
    private var legacy: LegacyBrowser? = null
    private var media3: MediaController? = null
    private var framework: FrameworkController? = null
    /** Every error message the car would have seen (Media3 sends a non-fatal error as a short-lived state). */
    private val errors = CopyOnWriteArrayList<String>()
    private val callback = object : FrameworkController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) { state?.errorMessage?.let { errors += it.toString() } }
    }

    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
    /** Waits up to [timeoutMs] for [check]; returns the elapsed ms, or -1 if it never held. */
    private fun within(timeoutMs: Long, check: () -> Boolean): Long {
        val start = SystemClock.elapsedRealtime()
        var tries = 0
        while (!check()) {
            if (SystemClock.elapsedRealtime() - start >= timeoutMs || ++tries >= 4_000) return -1
            Thread.sleep(50)
        }
        return SystemClock.elapsedRealtime() - start
    }
    private fun voice(query: String, extras: Bundle = Bundle()) = main { framework!!.transportControls.playFromSearch(query, extras) }

    @Before fun setup() {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS").close()
        runBlocking { sessions.signOut() }
        queueDir.deleteRecursively()
        // TD-1: a fixed 64 GB free (set before login), so a test emulator below the Keep free line does not have the
        // maintenance pass remove the unpinned track-1 for space before the catalogue sees it.
        val gib = 1L shl 30
        app.freeSpaceOverride = io.github.segno_app.core.testing.FakeFreeSpace(java.io.File(context.noBackupFilesDir, "music"), 1024 * gib)
            .also { it.setFree(64 * gib) }
    }

    @After fun teardown() {
        main {
            framework?.unregisterCallback(callback); framework = null
            legacy?.disconnect(); legacy = null
            media3?.let { it.clearMediaItems(); it.release() }; media3 = null
        }
        runBlocking { sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        queueDir.deleteRecursively()
        app.freeSpaceOverride = null
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    private fun connect(server: FakeSegnoServer, trackOneOnPhone: Boolean = false, trackThreeOnPhone: Boolean = false) {
        assertTrue(runBlocking { sessions.login(server.baseUrl, "synthetic", server.password) } == null)
        queueDir.deleteRecursively()
        val onPhone = listOfNotNull(
            SyntheticLibrary.albums[0].let { album -> album.tracks[0].takeIf { trackOneOnPhone }?.let { album to it } },
            SyntheticLibrary.albums[1].let { album -> album.tracks[0].takeIf { trackThreeOnPhone }?.let { album to it } })
        if (onPhone.isNotEmpty()) {
            within(30_000) { app.offlineLibrary.value != null }
            for ((album, track) in onPhone) {
                val write = checkNotNull(app.offlineLibrary.value!!.cache.begin(TrackKey(track.id, StreamFormat.RAW)))
                write.use {
                    it.output.write(track.bytes())
                    assertTrue(it.commit("audio/flac", SongFormat("flac"), TrackMeta(track.title, "Synthetic Artist", album.name, album.id, album.id, 2, 1, 1)))
                }
            }
            runBlocking { app.offlineLibrary.value!!.maintain() }
            for ((album, _) in onPhone) assertTrue("${album.id} in the catalogue", within(30_000) {
                indexHasAlbum(app, album.id)
            } >= 0)
        }
        val connected = CompletableFuture<Unit>()
        legacy = main {
            LegacyBrowser(context, ComponentName(context, PlaybackService::class.java), object : LegacyBrowser.ConnectionCallback() {
                override fun onConnected() { connected.complete(Unit) }
                override fun onConnectionFailed() { connected.completeExceptionally(AssertionError("Legacy connection failed")) }
            }, Bundle()).also { it.connect() }
        }
        connected.get(20, TimeUnit.SECONDS)
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        media3 = main { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }.get(20, TimeUnit.SECONDS)
        framework = main { FrameworkController(context, legacy!!.sessionToken.token as FrameworkSession.Token).also {
            it.registerCallback(callback, Handler(Looper.getMainLooper()))
        } }
        assertTrue(within(20_000) { main { framework!!.playbackState != null } } >= 0)
    }

    private fun song(id: String, title: String, album: String = "album-1", albumName: String = "Continuous Signal") =
        Song(id, title, album = albumName, artist = "Synthetic Artist", albumId = album, coverId = "album-1", duration = 2, suffix = "flac", track = 1)

    /**
     * Five new albums of one song each, in the index (the titled requests search it); the
     * list order is the `added` order, so aav-new-1 is the newest.
     */
    private fun albumLibrary(server: FakeSegnoServer) {
        val albums = (1..5).map { Album("aav-new-$it", "New $it", artist = "Synthetic Artist", coverId = "album-1", songCount = 1, created = "2026-10-2${it}T00:00:00Z") }
        server.albumList = albums
        server.listsInIndex = true
        server.segnoMedia.generatedSongs = albums.map { io.github.segno_app.core.testing.FakeSegnoMedia.GeneratedSong("${it.id}-1", it.id, 1) }
    }


    /** The server stopped answering and the link turned UNREACHABLE (OF-2: a counted failure and its confirming probe). */
    private fun awaitUnreachable() = assertTrue("the link turned unreachable", within(40_000) {
        app.reachability.failed()
        io.github.segno_app.core.library.CarFallback.browsePhone(app.reachability.state.value)
    } >= 0)

    /** V2b: a titled request that finds nothing tells the car and plays nothing else. */
    @Test(timeout = 90_000) fun v2TitledRequestWithoutAMatchTellsTheCar() {
        FakeSegnoServer().use { server ->
            albumLibrary(server)
            connect(server)
            voice("zzz nothing like this")
            assertTrue("error shown: $errors", within(15_000) { errors.any { it.startsWith("Couldn't find") } } >= 0)
            assertEquals(0, main { media3!!.mediaItemCount })
        }
    }

    /** V4 (V-F3): server down, nothing on the phone: nothing plays and the car gets a message. */
    @Test(timeout = 90_000) fun v4OfflineNothingOnThePhoneTellsTheCar() {
        FakeSegnoServer().use { server ->
            connect(server)
            server.goOffline()
            // The car must know the link is down first; then, with no local queue, nothing plays and the car gets a
            // message (Pv1 checks the wording).
            awaitUnreachable()
            voice("")
            assertTrue("error shown", within(20_000) { errors.isNotEmpty() } >= 0)
            assertEquals(0, main { media3!!.mediaItemCount })
            server.goOnline()
        }
    }
}
