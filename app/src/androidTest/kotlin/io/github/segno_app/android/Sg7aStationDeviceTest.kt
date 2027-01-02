package io.github.segno_app.android

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.session.MediaController
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.PlaybackConnection
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.android.playback.StationCommands
import io.github.segno_app.core.testing.FakeSegnoMedia
import io.github.segno_app.core.testing.FakeSegnoServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Stations (§10.1, design/spec.md) through the real UI and service, fake server and
 * synthetic library only: Calm starts from the Stations sheet (pill, check, the sheet closes; Segno picks two albums,
 * Segno Connect `load {stationId}`), Now Playing swaps shuffle/repeat for the dislike and Skip album and shows the
 * tag, Skip album and the dislike make Segno's §10.1 picks (no `skipped` on the dislike's; the dislike is Segno's own,
 * §7.9.5), Undo sends the `DELETE`, the queue sheet and Add to queue
 * are locked, pause keeps the station and playing an album ends it. The dislike is tapped with a third album queued
 * (station-only in the fake), so the next album plays. Under `tools/sg-7a/run-shots.py` (`-e g3Capture
 * true`) the host takes screenshots into build/qa/sg7a/shots.
 *
 * The synthetic tracks play about 2 s, so the checks run on a paused player: the station queue would otherwise play out.
 */
class Sg7aStationDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    private var connection: PlaybackConnection? = null
    private var player: MediaController? = null

    private fun exists(matcher: SemanticsMatcher) =
        try { compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() } catch (_: IllegalStateException) { false }
    private fun waitFor(what: SemanticsMatcher, timeoutMs: Long = 20_000) = compose.waitUntil(timeoutMs) { exists(what) }
    private fun waitTag(tag: String, timeoutMs: Long = 20_000) = waitFor(hasTestTag(tag), timeoutMs)
    private fun waitGone(tag: String) = compose.waitUntil(20_000) { !exists(hasTestTag(tag)) }
    private fun waitText(text: String) = waitFor(hasText(text, substring = true))
    /** [check] runs on the test thread; the player getters below hop to the main thread themselves. */
    private fun eventually(timeoutMs: Long = 20_000, check: () -> Boolean) = compose.waitUntil(timeoutMs) { check() }
    private fun <T> onPlayer(block: (MediaController) -> T): T {
        var out: Result<T>? = null
        instrumentation.runOnMainSync { out = runCatching { block(player!!) } }
        return out!!.getOrThrow()
    }
    /** Pauses and waits until nothing plays: Now Playing redraws while music plays, so Compose only idles when paused. */
    private fun pauseHere() { onPlayer { it.pause() }; eventually { !onPlayer { it.isPlaying } } }
    private fun station() = onPlayer { it.sessionExtras.getString(StationCommands.EXTRA_STATION) }
    private fun titles() = onPlayer { p -> (0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaMetadata.title.toString() } }

    /** As QuickQueueDeviceTest: a host handshake under the screenshot runner, else the test's own screenshot. */
    private fun capture(name: String) {
        compose.waitForIdle()
        Thread.sleep(400)
        if (InstrumentationRegistry.getArguments().getString("g3Capture") != "true") { deviceSnapshot(context, name); return }
        val ack = java.io.File(context.filesDir, "$name-ack")
        ack.delete()
        java.io.File(context.filesDir, "$name-ready").writeText("ready")
        for (attempt in 0 until 100) {
            if (ack.exists()) { ack.delete(); return }
            Thread.sleep(100)
        }
        error("Screenshot handshake timed out")
    }

    @Before fun setup() {
        org.junit.Assert.assertTrue("Refusing to sign out an app that is not an isolated test build", context.packageName.startsWith("io.github.segno_app.android."))
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS").close()
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
    }

    @After fun teardown() {
        instrumentation.runOnMainSync { player?.let { it.pause(); it.clearMediaItems() }; connection?.close() }
        player = null; connection = null
        app.reachability.reset()
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    private fun signIn(server: FakeSegnoServer) {
        assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", "synthetic-password") })
        awaitIndex(app)
        waitTag("home")
        compose.runOnIdle { connection = PlaybackConnection(context) }
        player = connection!!.controller.get(15, TimeUnit.SECONDS)
    }

    /** A [seconds] long 440 Hz WAV (8 kHz mono, 16 bit). */
    private fun tone(seconds: Int): ByteArray {
        val rate = 8_000; val frames = rate * seconds
        val buffer = java.nio.ByteBuffer.allocate(44 + frames * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(frames * 2)
        for (i in 0 until frames) buffer.putShort((1_500 * kotlin.math.sin(2 * Math.PI * 440 * i / rate)).toInt().toShort())
        return buffer.array()
    }

    private fun calls(server: FakeSegnoServer, station: String) =
        server.segnoMedia.stationRequests.filter { it.station == station }.map { it.exclude.orEmpty() }

    /** Starts Calm from the sheet and pauses as soon as its queue is in (Segno's two picks, the second excluding album-1). */
    private fun startCalm(server: FakeSegnoServer, shots: Boolean = false) {
        compose.onNodeWithTag("homeStations").performClick()
        waitTag("stationRow-calm")
        compose.onNodeWithTag("stationRow-unlistened").assertExists()
        compose.onNodeWithTag("stationRow-liked").assertExists()
        compose.onNodeWithTag("stationRow-energy").assertExists()
        if (shots) capture("sheet-idle.png")
        // B′4: the sheet stays open with a spinner on the row until the queue is in; the fake holds the first answer.
        val hold = java.util.concurrent.atomic.AtomicBoolean(true)
        server.beforeEndpoint = { path -> if (path == "live/command") { var n = 0; while (hold.get() && n++ < 100) Thread.sleep(100) } }
        compose.onNodeWithTag("stationRow-calm").performClick()
        waitTag("stationSpinner-calm")
        if (shots) capture("sheet-starting.png")
        hold.set(false)
        waitGone("stationsSheet")
        server.beforeEndpoint = null
        eventually { station() == "calm" && onPlayer { it.mediaItemCount } == 3 }
        compose.runOnIdle { player!!.pause() }
        assertEquals(listOf(emptyList(), listOf("album-1")), calls(server, "calm"))
        assertEquals(listOf("Signal One", "Signal Two", "Colour One"), titles())
        val api = server.segnoMedia.apiRequests
        // F3 (§7.9.4, §10.1): Segno picks and fills; the phone asks for no album and writes no list, only playback.
        assertTrue("no client pick or list write: $api", api.none { it.endsWith("/next") || it.startsWith("POST queues") || it.startsWith("PUT queues") })
        waitFor(hasTestTag("stationPill") and hasAnyDescendant(hasText("Calm")))
    }

    @Test(timeout = 240_000) fun calmFromTheSheetThenSkipDislikeUndoAndTheLock() {
        FakeSegnoServer().use { server ->
            // A third album only the station serves, so the dislike has a next album to play.
            server.segnoMedia.stationOnlyAlbums = listOf(io.github.segno_app.core.testing.SyntheticLibrary.stationOnlyAlbum)
            server.segnoMedia.stationAlbums = listOf("album-1", "album-2", "album-3")
            // 30 s songs (the synthetic ones last ~2 s): under Connect a skip and a dislike play, and the station queue must
            // not run out before the dislike and the queue's lock are checked. The screen is read only paused (pauseHere).
            server.segnoMedia.originalOverrides = listOf("track-1", "track-2", "track-3", "track-4").associateWith { tone(30) to "audio/wav" }
            signIn(server)
            waitTag("homeStations")
            capture("home-idle.png")
            startCalm(server, shots = true)
            capture("home-pill.png")
            // While actively playing, the running station has the check and choosing it again changes nothing.
            compose.runOnIdle { player!!.play() }
            eventually { onPlayer { it.isPlaying } }
            compose.onNodeWithTag("stationPill").performClick()
            waitTag("stationCheck-calm")
            capture("sheet-running.png")
            compose.onNodeWithTag("stationRow-calm").performClick()
            waitGone("stationsSheet")
            assertEquals("no new start for the playing station", 2, calls(server, "calm").size)
            compose.runOnIdle { player!!.pause() }

            // Now Playing during a station: dislike and Skip album instead of shuffle and repeat, the tag instead of the queue icon.
            compose.onNodeWithTag("miniPlayer").performClick()
            waitTag("stationSkipAlbum")
            compose.onNodeWithTag("stationDislike", true).assertExists()
            compose.onNodeWithTag("stationTag", true).assertExists()
            assertTrue(!exists(hasTestTag("shuffleRemaining")) && !exists(hasTestTag("upNextQueueIcon")))
            capture("nowplaying-station.png")

            // Skip album with a next album queued: album-1 goes, album-2 plays, `next` with skipped = album-1 brings album-3.
            // A done skip shows nothing, as on the Mac; only a failure says "Could not skip album".
            compose.onNodeWithTag("stationSkipAlbum").performClick()
            eventually { titles() == listOf("Colour One", "Light One") }
            eventually { calls(server, "calm").size >= 3 }
            assertEquals("album-1", server.segnoMedia.stationRequests.last { it.station == "calm" }.skipped)
            pauseHere()
            compose.waitForIdle()
            assertTrue("no snackbar after a done skip", !exists(hasText("Skipped", substring = true)) && !exists(hasText("Could not skip", substring = true)))
            val nextCalls = server.segnoMedia.stationRequests.size

            // Dislike: PUT first, then the skip without `skipped`; the notice with Undo; Undo sends only the DELETE.
            compose.onNodeWithTag("stationDislike").performClick()
            // Card: dislike → the next album plays (album-2 goes, album-3 is current); paused before the screen is read.
            eventually { titles() == listOf("Light One") && onPlayer { it.mediaMetadata.title?.toString() } == "Light One" }
            pauseHere()
            waitText("won't play on Calm")
            val notice = compose.onAllNodes(hasText("won't play on Calm", substring = true), true).fetchSemanticsNodes()
                .flatMap { node -> node.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.map { it.text } }
            assertEquals("the notice names the disliked album", listOf("“Colour Study” won't play on Calm"), notice)
            capture("dislike-snackbar.png")
            // The snackbar sits over the pill's slot; the pill keeps its space but is not clickable.
            compose.onNodeWithTag("upNext").assertIsNotEnabled()
            // F3 (§7.9.5 `dislike`): Segno records the dislike itself; the phone sends no PUT.
            assertEquals(setOf("album-2"), server.segnoMedia.dislikes["calm"]?.toSet())
            assertTrue(server.segnoMedia.dislikeRequests.isEmpty())
            eventually { server.segnoMedia.stationRequests.size > nextCalls }
            assertTrue("no skipped on the dislike's next",
                server.segnoMedia.stationRequests.drop(nextCalls).all { it.skipped == null })
            compose.onNodeWithText("Undo").performClick()
            eventually { server.segnoMedia.dislikeRequests.size == 1 }
            assertEquals(FakeSegnoMedia.DislikeRequest("DELETE", "calm", "album-2"), server.segnoMedia.dislikeRequests.last())
            assertEquals("Undo does not bring an album back", "calm", station())
            eventually { !exists(hasText("won't play on Calm", substring = true)) }
            compose.onNodeWithTag("upNext").assertIsEnabled()
            compose.runOnIdle { player!!.pause() }

            // BP-CONN-40: a DJ queue is edited like any other: a swipe removes the song, Add to queue adds the album.
            val before = titles()
            compose.onNodeWithTag("upNext").performClick()
            waitTag("queueSheet")
            val row = hasText("Light One") and hasAnyAncestor(hasTestTag("queueList"))
            waitFor(row)
            compose.onNode(row, true).performTouchInput { swipeLeft() }
            eventually { titles().size == before.size - 1 }
            capture("queue-dj-edit.png")
            compose.onNodeWithTag("queueSheet").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.Dismiss)
            waitGone("queueSheet")
            // The sheet was opened from Home's Up next: no player to collapse.
            waitGone("nowPlaying")

            compose.onNodeWithTag("album-album-1").performTouchInput { longClick() }
            waitTag("albumSheet")
            compose.onNodeWithText("Add to queue").performClick()
            eventually { titles().size > before.size - 1 }
            assertEquals("the queue stays the DJ's", "calm", station())
        }
    }

    @Test(timeout = 240_000) fun pauseKeepsTheStationAndPlayingAnAlbumEndsIt() {
        FakeSegnoServer().use { server ->
            signIn(server)
            startCalm(server)
            // Pause (already paused by startCalm) keeps the station: pill, marker, lock.
            Thread.sleep(1_000)
            assertEquals("calm", station())
            compose.onNodeWithTag("stationPill").assertExists()

            // Playing an album replaces the queue: the station ends, the UI goes back to the plain look at once.
            // (album-2: album-1 is the playing album, whose page's button pauses and resumes instead of replacing.)
            compose.onNodeWithTag("album-album-2").performClick()
            waitTag("playAlbum")
            compose.onNodeWithTag("playAlbum").performClick()
            eventually { station() == null && titles() == listOf("Colour One") }
            compose.runOnIdle { player!!.pause() }
            compose.onNodeWithContentDescription("Back").performClick()
            waitTag("homeStations")
            assertTrue(!exists(hasTestTag("stationPill")))
            // Edits work again: Add to queue from the album sheet adds album-1.
            compose.onNodeWithTag("album-album-1").performTouchInput { longClick() }
            waitTag("albumSheet")
            compose.onNodeWithText("Add to queue").performClick()
            eventually { titles() == listOf("Colour One", "Signal One", "Signal Two") }
            waitGone("albumSheet")
            compose.onNodeWithTag("miniPlayer").performClick()
            waitTag("shuffleRemaining")
            compose.onNodeWithTag("upNextQueueIcon", true).assertExists()
            assertTrue(!exists(hasTestTag("stationDislike")) && !exists(hasTestTag("stationTag")))
            capture("nowplaying-plain.png")
            compose.onNodeWithContentDescription("Collapse player").performClick()
            waitGone("nowPlaying")
            compose.runOnIdle { player!!.pause() }

            // Unreachable: an open sheet's rows grey out with "Needs the server" (the list of this session stays,
            // StationList), and Home has no DJs button while offline (offline is a
            // plain fallback). The server stops answering and the app learns it from pings.
            compose.onNodeWithTag("homeStations").performClick()
            waitTag("stationRow-calm")
            server.goOffline()
            val session = (app.sessions.state.value as io.github.segno_app.android.session.SessionState.Connected).session
            eventually(60_000) { pingServer(app, session); !app.reachability.state.value.reachable }
            waitText("Needs the server")
            capture("sheet-unreachable.png")
            assertTrue("no DJs button offline", !exists(hasTestTag("homeStations")) && !exists(hasTestTag("stationPill")))
        }
    }
}
