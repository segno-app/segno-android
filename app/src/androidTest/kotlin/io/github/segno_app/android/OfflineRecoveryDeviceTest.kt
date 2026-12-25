package io.github.segno_app.android

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.*
import io.github.segno_app.core.cache.*
import io.github.segno_app.core.playback.*
import io.github.segno_app.core.testing.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.logging.*

class OfflineRecoveryDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun eventually(check: () -> Boolean) = compose.waitUntil(20_000) {
        var ok = false; compose.runOnIdle { ok = check() }; ok
    }
    /** Airplane mode is a device-wide setting: opt-in, test emulators only; the finally block restores the recorded value. */
    private fun airplaneMode(enabled: Boolean) = SystemSettings.setAirplaneMode(enabled)

    @Test(timeout = 120_000) fun serverOutageWaitsAtBoundaryShowsCountdownAndAutomaticallyResumes() {
        SystemSettings.assumeAllowed("serverOutageWaitsAtBoundary (toggles airplane mode)")
        Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = Level.OFF
        val app = context.applicationContext as SegnoApp
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        lateinit var core: PlaybackController
        PlaybackDiagnostics.controllerCreated = { core = it }
        FakeSegnoServer().use { server ->
            var connection: PlaybackConnection? = null
            var player: MediaController? = null
            try {
                assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", "synthetic-password") })
                compose.waitUntil(15_000) { compose.onAllNodesWithTag("album-album-1").fetchSemanticsNodes().isNotEmpty() }
                eventually { app.trackCache != null }
                val cache = app.trackCache!!
                val key = TrackKey("track-1", StreamFormat.RAW)
                plantCopy(cache, key, SyntheticLibrary.albums.first().tracks.first().bytes("raw"), app.library)
                compose.runOnIdle { connection = PlaybackConnection(context) }
                player = connection!!.controller.get(15, TimeUnit.SECONDS)
                context.startActivity(Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                compose.runOnIdle { compose.activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                val connected = app.sessions.state.value as io.github.segno_app.android.session.SessionState.Connected
                runBlocking { io.github.segno_app.android.artwork.CoverArtFetcher(context, connected.session)
                    .bytes(io.github.segno_app.android.artwork.CoverArt("cv_album-1", io.github.segno_app.core.segno.CoverClass.LARGE)) }
                val allowSuccessor = java.util.concurrent.CountDownLatch(1)
                // The successor's Segno stream or download (/songs/track-2/…) is held until the outage.
                server.beforeEndpoint = { path -> if (path.startsWith("songs/track-2/")) allowSuccessor.await(30, TimeUnit.SECONDS) }

                compose.runOnIdle {
                    player.setMediaItems(listOf("track-1", "track-2").mapIndexed { i, id ->
                        SegnoPlayer.mediaItem(QueueEntry(id, title = "Signal ${i + 1}", artist = "Synthetic Artist",
                            album = "Continuous Signal", coverArtId = "cv_album-1", durationMs = 2083))
                    })
                    player.prepare()
                }
                // Prepare paused: Compose idle waits can miss the entire two-second playing window.
                // Observe playback without Compose idle synchronization, which can outlast this short fixture.
                eventually { core.state.value.isPrepared && core.currentIndex == 0 }
                compose.runOnIdle { player.play() }
                var outageStarted = false
                // MediaController commands cross the session asynchronously. Sample on main without waiting
                // for Compose animations to settle, and cut the server in the same turn as the predicate.
                for (attempt in 0 until 800) {
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        if (core.state.value.isActuallyPlaying && core.playWhenReady && core.currentIndex == 0) {
                            server.goOffline(); allowSuccessor.countDown(); outageStarted = true
                        }
                    }
                    if (outageStarted) break
                    Thread.sleep(25)
                }
                assertTrue("First track never prepared with playback intent before the outage", outageStarted)
                airplaneMode(true)
                eventually { core.state.value.waiting != null }
                compose.runOnIdle {
                    assertEquals(1, core.currentIndex)
                    assertEquals("track-1", core.completedPlayback?.songId)
                    assertEquals(0, core.positionMs)
                    assertTrue(core.playWhenReady)
                }
                eventually { player.sessionExtras.getBoolean("waiting") && player.playbackState == Player.STATE_BUFFERING }
                compose.onNodeWithTag("miniPlayerPlay").assertIsEnabled()
                compose.onNodeWithContentDescription("Play").assertIsDisplayed()
                compose.onNodeWithContentDescription("Retry now").assertDoesNotExist()
                compose.onNodeWithTag("miniPlayerSpinner").assertIsDisplayed()
                deviceSnapshot(context, "bf4-mini-waiting.png")
                var beforeMiniRetry = 0L
                compose.runOnIdle { beforeMiniRetry = core.recovery.waiting!!.retryAtMs }
                compose.onNodeWithTag("miniPlayerPlay").performClick()
                eventually { core.recovery.waiting!!.retryAtMs != beforeMiniRetry }
                compose.runOnIdle { assertTrue(core.recovery.waiting!!.autoResume) }
                compose.onNodeWithTag("miniPlayer").performClick()
                compose.waitUntil(15_000) { compose.onAllNodesWithText("Waiting for connection", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                compose.onAllNodesWithText("Waiting for connection", substring = true, useUnmergedTree = true).onFirst().assertIsDisplayed()
                compose.onNodeWithText("Retrying", substring = true, useUnmergedTree = true).assertIsDisplayed()
                // PF-2 item 3: the offline state is one line, the play button stays on screen, and the countdown follows
                // the real backoff (1, 2, 4 ... s) instead of staying at its first value.
                compose.onNodeWithTag("nowPlayingPlay").assertIsDisplayed()
                val seen = sortedSetOf<String>()
                var longest = 0
                val until = android.os.SystemClock.elapsedRealtime() + 14_000
                for (attempt in 0 until 70) {
                    if (android.os.SystemClock.elapsedRealtime() >= until || (longest >= 4 && seen.size >= 3)) break
                    val label = compose.onNodeWithTag("retryCountdown", useUnmergedTree = true).fetchSemanticsNode().config
                        .let { c -> if (c.contains(androidx.compose.ui.semantics.SemanticsProperties.Text)) c[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString { it.text } else "" }
                    seen += label
                    longest = maxOf(longest, Regex("in (\\d+) s").find(label)?.groupValues?.get(1)?.toInt() ?: 0)
                    Thread.sleep(200)
                }
                assertTrue("Countdown never moved past 3 s: $seen", longest >= 3 && seen.size >= 3)
                compose.onNodeWithTag("nowPlayingPlay").assertIsEnabled()
                compose.onNodeWithContentDescription("Play").assertIsDisplayed()
                compose.onNodeWithContentDescription("Retry now").assertDoesNotExist()
                compose.onNodeWithTag("nowPlayingSpinner").assertIsDisplayed()
                compose.onNodeWithText("Retry now").assertDoesNotExist()
                deviceSnapshot(context, "bf4-waiting.png")
                var beforeRetry = 0L
                compose.runOnIdle { beforeRetry = core.recovery.waiting!!.retryAtMs }
                compose.onNodeWithTag("nowPlayingPlay").performClick()
                eventually { core.recovery.waiting!!.retryAtMs != beforeRetry }
                compose.runOnIdle {
                    assertTrue(core.recovery.waiting!!.autoResume)
                    assertTrue(player.playWhenReady)
                    assertEquals(1, core.currentIndex)
                }
                server.goOnline()
                airplaneMode(false)
                // Observe actual engine playback, rather than just preserved playWhenReady or Finished.
                var resumed = false
                for (attempt in 0 until 800) {
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        resumed = core.state.value.waiting == null && core.currentEntry?.songId == "track-2" &&
                            core.state.value.isActuallyPlaying && player.isPlaying
                    }
                    if (resumed) break
                    Thread.sleep(25)
                }
                assertTrue("Retry must preserve intent and reconnect must play", resumed)
                java.io.File(context.getExternalFilesDir(null), "p44-offline.txt").writeText(
                    "Airplane on while playing cached first track; uncached boundary waited; mini and full Play icons with spinner rings enabled; live countdown advanced; Retry preserved autoResume; airplane off resumed actual engine/session playback.\n")
            } finally {
                SystemSettings.restoreAll()
                server.goOnline()
                compose.runOnIdle { player?.clearMediaItems(); connection?.close() }
                PlaybackDiagnostics.controllerCreated = null
                context.stopService(Intent(context, PlaybackService::class.java))
                runBlocking { app.sessions.signOut() }
            }
        }
    }
}
