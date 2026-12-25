package io.github.segno_app.android

import android.content.Intent
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.SegnoPlayer
import io.github.segno_app.android.playback.PlaybackConnection
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.core.playback.BackgroundWorkPolicy
import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.testing.FakeSegnoServer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * BAT-7 (F3): with no UI or controller bound, the deep-sleep release unstarts the playback service, so it is destroyed
 * (not left started); a media-button Play then cold-starts the service through Media3's MediaButtonReceiver and
 * onPlaybackResumption and resumes at the paused position. Needs a `-Psegno.qaAuto=true` build (the receiver is enabled
 * only there). No activity is launched; the in-process fake server; a generated 4 min WAV.
 *
 * Instrumentation is exempt from the background-start restriction, so this checks the wiring; a real phone (headset, BT,
 * lock screen, Auto) stays the proof that Android lets the media button start the service from the background.
 */
@UnstableApi
class Bat7ServiceStopDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp

    private fun shell(command: String): String =
        instrumentation.uiAutomation.executeShellCommand(command).use { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes()) }
        }
    private fun <T> onMain(read: () -> T): T { var value: T? = null; instrumentation.runOnMainSync { value = read() }; @Suppress("UNCHECKED_CAST") return value as T }
    private fun waitFor(what: String, timeoutMs: Long, check: () -> Boolean) {
        val until = System.nanoTime() + timeoutMs * 1_000_000
        var steps = 0
        while (!check()) {
            assertTrue("timed out: $what", System.nanoTime() < until && steps++ < timeoutMs / 100 + 20)
            Thread.sleep(100)
        }
    }
    private fun serviceRunning(): Boolean =
        shell("dumpsys activity services ${context.packageName}/${PlaybackService::class.java.name}").contains("ServiceRecord")

    private fun wav(seconds: Int, hz: Int): ByteArray {
        val rate = 8_000; val frames = rate * seconds
        val buffer = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(frames * 2)
        for (i in 0 until frames) buffer.putShort((3_000 * kotlin.math.sin(2 * Math.PI * hz * i / rate)).toInt().toShort())
        return buffer.array()
    }

    @Test(timeout = 6 * 60_000L) fun afterTheReleaseTheUnboundServiceStopsAndAMediaButtonResumesAtThePosition() {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        FakeSegnoServer().use { server ->
            server.segnoMedia.originalOverrides = mapOf("bat7-long" to (wav(240, 440) to "audio/wav"))
            var connection: PlaybackConnection? = null
            var resumed: PlaybackConnection? = null
            try {
                assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", "synthetic-password") })
                instrumentation.runOnMainSync { connection = PlaybackConnection(context) }
                val p: MediaController = connection!!.controller.get(15, TimeUnit.SECONDS)
                val entry = QueueEntry("bat7-long", title = "bat7-long", artist = "Synthetic Artist", album = "BAT-7",
                    albumId = "album-1", coverArtId = "cv_album-1", durationMs = 240_000, formatName = "WAV")
                instrumentation.runOnMainSync { p.setMediaItems(listOf(SegnoPlayer.mediaItem(entry))); p.prepare(); p.play() }
                waitFor("playing", 30_000) { onMain { p.isPlaying } }
                Thread.sleep(6_000)
                instrumentation.runOnMainSync { p.pause() }
                waitFor("paused", 10_000) { onMain { !p.isPlaying } }
                val paused = onMain { p.currentPosition }
                val pausedAt = System.nanoTime()
                // Nothing bound from here on: only the start (Media3's own startForegroundService) keeps the service.
                instrumentation.runOnMainSync { connection?.close(); connection = null }

                // 1. The release unstarts the service: destroyed shortly after the grace, not before it.
                waitFor("service destroyed after the release", BackgroundWorkPolicy.DEEP_SLEEP_GRACE_MS + 30_000) { !serviceRunning() }
                val stoppedAfterMs = (System.nanoTime() - pausedAt) / 1_000_000
                assertTrue("stopped before the grace ($stoppedAfterMs ms)", stoppedAfterMs >= BackgroundWorkPolicy.DEEP_SLEEP_GRACE_MS - 1_000)
                android.util.Log.i("Bat7ServiceStop", "service destroyed $stoppedAfterMs ms after the pause; paused at $paused ms")

                // 2. A media-button Play with no session: Media3's MediaButtonReceiver cold-starts the service, resumption
                // installs the local copy at the paused position and plays.
                Thread.sleep(2_000)
                shell("cmd media_session dispatch play")
                waitFor("service started by the media button", 15_000) { serviceRunning() }
                instrumentation.runOnMainSync { resumed = PlaybackConnection(context) }
                val r: MediaController = resumed!!.controller.get(15, TimeUnit.SECONDS)
                waitFor("playing after the media button", 20_000) { onMain { r.isPlaying && r.currentPosition > 0 } }
                val position = onMain { r.currentPosition }
                assertEquals("the paused track", "bat7-long", onMain { r.currentMediaItem?.mediaMetadata?.title?.toString() })
                assertTrue("resumed at $position, paused at $paused", kotlin.math.abs(position - paused) <= 2_000)
                android.util.Log.i("Bat7ServiceStop", "resumed at $position ms")
            } finally {
                instrumentation.runOnMainSync {
                    resumed?.controller?.takeIf { it.isDone }?.get()?.clearMediaItems()
                    connection?.close(); resumed?.close()
                }
                context.stopService(Intent(context, PlaybackService::class.java))
                runBlocking { app.sessions.signOut() }
            }
        }
    }
}
