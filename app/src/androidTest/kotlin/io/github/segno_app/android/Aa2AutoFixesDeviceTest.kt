package io.github.segno_app.android

import android.content.ComponentName
import android.content.Intent
import android.media.session.MediaController as FrameworkController
import android.media.session.MediaSession as FrameworkSession
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.core.testing.FakeSegnoServer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import androidx.media3.session.legacy.MediaBrowserCompat as LegacyBrowser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** AA-2 DHU findings, through the client Android Auto uses (MediaBrowserCompat plus the framework MediaController). */
@UnstableApi
class Aa2AutoFixesDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val sessions get() = (context.applicationContext as SegnoApp).sessions
    private var legacy: LegacyBrowser? = null
    private var media3: MediaBrowser? = null

    private fun shell(command: String): String {
        val fd = instrumentation.uiAutomation.executeShellCommand(command)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { String(it.readBytes()) }
    }
    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
    private fun eventually(what: String, timeoutMs: Long = 20_000, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var tries = 0
        while (!check()) {
            assertTrue("Timed out: $what", SystemClock.elapsedRealtime() < deadline && ++tries < 4_000)
            Thread.sleep(25)
        }
    }

    @Before fun setup() {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS").close()
        runBlocking { sessions.signOut() }
    }

    @After fun teardown() {
        main { legacy?.disconnect(); legacy = null; media3?.let { it.clearMediaItems(); it.release() }; media3 = null }
        runBlocking { sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    private fun connect(server: FakeSegnoServer, waitFor: String = "album-1"): LegacyBrowser {
        assertTrue(runBlocking { sessions.login(server.baseUrl, "synthetic", "synthetic-password") } == null)
        val app = context.applicationContext as SegnoApp
        eventually("the index holds $waitFor") { indexHasAlbum(app, waitFor) }
        val connected = CompletableFuture<Unit>()
        legacy = main {
            LegacyBrowser(context, ComponentName(context, PlaybackService::class.java), object : LegacyBrowser.ConnectionCallback() {
                override fun onConnected() { connected.complete(Unit) }
                override fun onConnectionFailed() { connected.completeExceptionally(AssertionError("Legacy connection failed")) }
            }, Bundle()).also { it.connect() }
        }
        connected.get(20, TimeUnit.SECONDS)
        return legacy!!
    }

    private fun children(browser: LegacyBrowser, parent: String): List<LegacyBrowser.MediaItem> {
        val loaded = CompletableFuture<List<LegacyBrowser.MediaItem>>()
        main { browser.subscribe(parent, Bundle(), object : LegacyBrowser.SubscriptionCallback() {
            override fun onChildrenLoaded(parentId: String?, children: MutableList<LegacyBrowser.MediaItem>?, options: Bundle?) { loaded.complete(children.orEmpty().toList()) }
            override fun onError(parentId: String?, options: Bundle?) { loaded.completeExceptionally(AssertionError("onError $parent")) }
        }) }
        return try { loaded.get(20, TimeUnit.SECONDS) } finally { main { browser.unsubscribe(parent) } }
    }

    /** Android Auto plays an item flagged playable on tap, even when it is also browsable: albums must open their track list. */
    @Test(timeout = 120_000) fun albumsAndPlaylistsOpenTheirTrackListsInAuto() {
        FakeSegnoServer().use { server ->
            val browser = connect(server)
            val shelves = listOf("home/newest", "playlists", "artist/artist-1")
            for (shelf in shelves) {
                val items = children(browser, shelf)
                assertTrue("$shelf has items", items.isNotEmpty())
                for (item in items) {
                    assertTrue("${item.mediaId} browsable", item.isBrowsable)
                    assertFalse("${item.mediaId} must not be playable on tap", item.isPlayable)
                }
            }
            val tracks = children(browser, "album/album-1")
            assertEquals(listOf("track/track-1@album/album-1", "track/track-2@album/album-1"), tracks.map { it.mediaId })
            assertTrue(tracks.all { it.isPlayable && !it.isBrowsable })
            assertEquals(listOf("track/track-1@playlist/playlist-1", "track/track-3@playlist/playlist-1"), children(browser, "playlist/playlist-1").map { it.mediaId })
            // Still playable as a whole by id (voice, resume), from the top.
            val framework = main { FrameworkController(context, browser.sessionToken.token as FrameworkSession.Token) }
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            main { framework.transportControls.playFromMediaId("album/album-1", null) }
            eventually("album queued from the top") { main { framework.queue?.size == 2 && framework.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) == "Signal One" } }
            main { framework.transportControls.pause() }
        }
    }

    /**
     * AA-2: requests Auto or the Assistant can send that name nothing playable (a query without results,
     * a folder id; an empty voice query is "Play music", see Aa3StartQueueDeviceTest) are refused without touching the queue. Before the fix they reached the
     * player, whose `song/` requirement threw (`IllegalArgumentException`, logged by Guava's future listener).
     */
    @Test(timeout = 120_000) fun unplayableAutoRequestsLeaveThePlayerAlone() {
        FakeSegnoServer().use { server ->
            val browser = connect(server)
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val framework = main { FrameworkController(context, browser.sessionToken.token as FrameworkSession.Token) }
            main { framework.transportControls.playFromMediaId("album/album-1", null) }
            eventually("album queued") { main { framework.queue?.size == 2 && framework.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) == "Signal One" } }
            main { framework.transportControls.pause() }
            main {
                framework.transportControls.playFromSearch("no such music anywhere", Bundle())
                framework.transportControls.playFromMediaId("home/newest", null)
                framework.transportControls.prepareFromMediaId("playlists", null)
            }
            // Give the requests time to resolve; the queue must stay as it was.
            Thread.sleep(3_000)
            assertEquals(2, main { framework.queue?.size })
            assertEquals("Signal One", main { framework.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) })
            // The queue also survived the unfixed build, so it cannot tell a clean refusal from the old exception path: that one
            // reached SegnoPlayer's `require(song/...)` and logged "Failed requirement" (one line per request, unfixed).
            val log = shell("logcat -d -v brief --pid=${android.os.Process.myPid()}").lines()
            assertTrue("the app's log is readable", log.size > 10)
            val failed = log.filter { "Failed requirement" in it }
            assertTrue("a request reached the player and threw: ${failed.take(3)}", failed.isEmpty())
        }
    }

    /** "Play <album> on Segno": the voice query plays the best search match (the first album or track) from its container. */
    @Test(timeout = 120_000) fun voiceSearchPlaysTheFirstMatch() {
        FakeSegnoServer().use { server ->
            val browser = connect(server)
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val framework = main { FrameworkController(context, browser.sessionToken.token as FrameworkSession.Token) }
            // What Auto checks before it offers search and voice: the root's search flag and the session's actions.
            assertTrue("root advertises search", main { browser.extras?.getBoolean("android.media.browse.SEARCH_SUPPORTED") } == true)
            eventually("session actions published") { main { framework.playbackState != null } }
            assertTrue("session advertises play-from-search",
                main { framework.playbackState!!.actions and android.media.session.PlaybackState.ACTION_PLAY_FROM_SEARCH } != 0L)
            main { framework.transportControls.playFromSearch("continuous signal", Bundle()) }
            eventually("first match playing") {
                main { framework.queue?.size == 2 && framework.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) == "Signal One" &&
                    framework.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING }
            }
            main { framework.transportControls.pause() }
        }
    }

    /** Voice search whose best match is a track (no album or artist match): its container plays from that track. */
    @Test(timeout = 120_000) fun voiceSearchPlaysATrackMatchFromItsAlbum() {
        FakeSegnoServer().use { server ->
            val browser = connect(server)
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val framework = main { FrameworkController(context, browser.sessionToken.token as FrameworkSession.Token) }
            eventually("session actions published") { main { framework.playbackState != null } }
            main { framework.transportControls.playFromSearch("signal two", Bundle()) }
            eventually("the matched track playing from its album") {
                main { framework.queue?.size == 2 && framework.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) == "Signal Two" &&
                    framework.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING }
            }
            main { framework.transportControls.pause() }
        }
    }

    /** Android Auto's queue view: tapping an entry sends skipToQueueItem; that entry must become current and play. */
    @Test(timeout = 120_000) fun queueTapFromTheFrameworkControllerPlaysThatItem() {
        FakeSegnoServer().use { server ->
            server.segnoMedia.generatedSongs = listOf(
                io.github.segno_app.core.testing.FakeSegnoMedia.GeneratedSong("long-3", "album-1", 3),
                io.github.segno_app.core.testing.FakeSegnoMedia.GeneratedSong("long-4", "album-1", 4),
            )
            val titles = listOf("Signal One", "Signal Two", "Track album-1.3", "Track album-1.4")
            val browser = connect(server)
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val framework = main { FrameworkController(context, browser.sessionToken.token as FrameworkSession.Token) }
            media3 = main { MediaBrowser.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }.get(20, TimeUnit.SECONDS)
            main { framework.transportControls.playFromMediaId("album/album-1", null) }
            eventually("four queue items") { main { framework.queue?.size == 4 } }
            eventually("playing the first") { main { media3!!.isPlaying && media3!!.currentMediaItemIndex == 0 } }
            for (target in listOf(2, 1, 3)) {
                val queueId = main { framework.queue!![target].queueId }
                main { framework.transportControls.skipToQueueItem(queueId) }
                eventually("queue tap on $target plays it") {
                    main { media3!!.currentMediaItemIndex == target && media3!!.isPlaying &&
                        framework.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) == titles[target] &&
                        framework.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING }
                }
                // Also while paused: the tapped entry becomes current (Auto then shows it and Play resumes it).
                main { framework.transportControls.pause() }
                eventually("paused") { main { !media3!!.isPlaying } }
                main { framework.transportControls.play() }
            }
            main { framework.transportControls.pause() }
        }
    }
}
