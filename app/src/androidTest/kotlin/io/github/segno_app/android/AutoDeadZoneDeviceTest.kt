package io.github.segno_app.android

import androidx.media3.common.util.UnstableApi
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.core.connectivity.Reachability.Link
import io.github.segno_app.core.library.CarFallback
import io.github.segno_app.core.testing.FakeSegnoServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * ADR-015 §9 (dead zone on the device): Android Auto (the DHU on the primary) browsing the app counts as
 * attended, so with the app idle (screen off, nothing playing) and the server gone, the car's next root request (its
 * `reachability.refresh`) turns the link UNREACHABLE within OF-2's count and the car switches to the phone's music.
 * Opt-in (`-e sg3dDeadZone true`), a qaAuto build, run with the DHU connected: Android Auto must be connected to this
 * test build's media service (`SegnoApp.carBrowsing`); without it the test is skipped, which is not a pass.
 */
@UnstableApi
class AutoDeadZoneDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp

    private fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).close()
    private fun within(ms: Long, check: () -> Boolean): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) { if (check()) return true; Thread.sleep(200) }
        return check()
    }

    @Test(timeout = 300_000) fun aCarBrowsingAnIdleSegnoInADeadZoneSwitchesToThePhonesMusic() {
        assumeTrue("opt-in (-e sg3dDeadZone true, DHU connected)", InstrumentationRegistry.getArguments().getString("sg3dDeadZone") == "true")
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        FakeSegnoServer().use { server ->
            try {
                runBlocking { app.sessions.signOut() }
                assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", server.password) })
                assertTrue("the index", within(30_000) { indexHasAlbum(app, "album-1") })
                shell("input keyevent KEYCODE_HOME")
                assumeTrue("Android Auto connected to this build (open Segno on the DHU)", within(120_000) { app.carBrowsing.browsing.value })
                // Android Auto may resume the last queue on connect (playback resumption): stop it, the app idles.
                if (app.playbackActive.value) {
                    var connection: io.github.segno_app.android.playback.PlaybackConnection? = null
                    instrumentation.runOnMainSync { connection = io.github.segno_app.android.playback.PlaybackConnection(context) }
                    val controller = connection!!.controller.get(15, java.util.concurrent.TimeUnit.SECONDS)
                    instrumentation.runOnMainSync { controller.stop(); controller.clearMediaItems(); connection!!.close() }
                }
                shell("input keyevent KEYCODE_SLEEP")
                // Idle for OF-1b r1 is "not visible and not playing" (Attendance). With Android Auto projecting, the emulator's
                // screen may stay on; that only matters for BAT-2's quiet, not for attendance.
                assertTrue("idle: not visible, nothing playing (visible=${app.transferGate.visible.value} playing=${app.playbackActive.value})",
                    within(15_000) { !app.transferGate.visible.value && !app.playbackActive.value })
                assertEquals(Link.ONLINE, app.reachability.state.value.link)
                val start = android.os.SystemClock.elapsedRealtime()
                server.goOffline()
                // What the car's next root request does (AutoLibraryCallback.onGetLibraryRoot): a fresh verdict.
                runBlocking { app.reachability.refresh(0) }
                val switched = within(60_000) { CarFallback.browsePhone(app.reachability.state.value) }
                val ms = android.os.SystemClock.elapsedRealtime() - start
                android.util.Log.i("SG3D", "dead zone: browsePhone=$switched after ${ms}ms link=${app.reachability.state.value.link}")
                instrumentation.sendStatus(0, android.os.Bundle().apply { putString("sg3d", "browsePhone=$switched ms=$ms") })
                assertTrue("the car switched to the phone's music", switched)
                assertTrue("still attended by the car", app.carBrowsing.browsing.value)
                // The way back: the server answers again; the views switch back once it answered.
                server.goOnline()
                assertTrue("online again", within(90_000) { app.reachability.state.value.link == Link.ONLINE })
            } finally {
                server.goOnline()
                shell("input keyevent KEYCODE_WAKEUP")
                runBlocking { app.sessions.signOut() }
            }
        }
    }
}
