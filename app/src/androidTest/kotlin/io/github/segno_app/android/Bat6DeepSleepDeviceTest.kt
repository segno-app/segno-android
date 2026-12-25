package io.github.segno_app.android

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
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
import org.junit.Rule
import org.junit.Test

/**
 * BAT-6 (d): deep sleep through the real app, service, Media3 and the in-process fake server, with the app
 * sent Home (a generated 4 min WAV, no system setting changed; run it on a test role).
 *  1. Pause: PlaybackService leaves the foreground within ~70 s, and not before the deep-sleep release (BAT-6d: the drop
 *     follows the release; the notification may go with it). The emulator stays awake, so this checks the
 *     wiring, not the wall-clock timing (unit tests cover that with a fake clock).
 *  2. A media-key Play (`cmd media_session dispatch play`) plays again within 5 s, within 1 s of the paused position, and
 *     the service is foreground again.
 *  3. A call-like transient focus loss held for 70 s: the service stays foreground throughout; abandoned,
 *     playback resumes and the service is foreground.
 */
@UnstableApi
class Bat6DeepSleepDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    private val pastGraceMs = BackgroundWorkPolicy.DEEP_SLEEP_GRACE_MS + 10_000

    private fun shell(command: String): String =
        instrumentation.uiAutomation.executeShellCommand(command).use { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes()) }
        }
    private fun <T> onMain(read: () -> T): T { var value: T? = null; instrumentation.runOnMainSync { value = read() }; @Suppress("UNCHECKED_CAST") return value as T }
    private fun waitFor(what: String, timeoutMs: Long, check: () -> Boolean) {
        val until = System.nanoTime() + timeoutMs * 1_000_000
        var steps = 0
        while (!onMain(check)) {
            assertTrue("timed out: $what", System.nanoTime() < until && steps++ < 10_000)
            Thread.sleep(50)
        }
    }
    private fun serviceForeground(): Boolean =
        shell("dumpsys activity services ${context.packageName}/${PlaybackService::class.java.name}").contains("isForeground=true")
    private fun waitForForeground(expected: Boolean, timeoutMs: Long) {
        val until = System.nanoTime() + timeoutMs * 1_000_000
        var steps = 0
        while (serviceForeground() != expected) {
            assertTrue("service foreground=$expected timed out", System.nanoTime() < until && steps++ < timeoutMs / 250 + 20)
            Thread.sleep(250)
        }
    }
    private fun mediaNotificationPosted() = context.getSystemService(NotificationManager::class.java).activeNotifications
        .any { it.notification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION) }

    private fun wav(seconds: Int, hz: Int): ByteArray {
        val rate = 8_000; val frames = rate * seconds
        val buffer = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(frames * 2)
        for (i in 0 until frames) buffer.putShort((3_000 * kotlin.math.sin(2 * Math.PI * hz * i / rate)).toInt().toShort())
        return buffer.array()
    }

    @Test(timeout = 9 * 60_000L) fun deepSleepDropsForegroundAndPlayResumesAtThePosition() {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        FakeSegnoServer().use { server ->
            server.segnoMedia.originalOverrides = mapOf("bat6-long" to (wav(240, 440) to "audio/wav"))
            var connection: PlaybackConnection? = null
            var player: MediaController? = null
            val audio = context.getSystemService(AudioManager::class.java)
            val call = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener { }.build()
            try {
                assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", "synthetic-password") })
                compose.waitUntil(30_000) { compose.onAllNodesWithTag("album-album-1").fetchSemanticsNodes().isNotEmpty() }
                compose.runOnIdle { connection = PlaybackConnection(context) }
                player = connection!!.controller.get(15, TimeUnit.SECONDS)
                val p = player!!
                val entry = QueueEntry("bat6-long", title = "bat6-long", artist = "Synthetic Artist", album = "BAT-6",
                    albumId = "album-1", coverArtId = "cv_album-1", durationMs = 240_000, formatName = "WAV")
                instrumentation.runOnMainSync { p.setMediaItems(listOf(SegnoPlayer.mediaItem(entry))); p.prepare(); p.play() }
                waitFor("playing", 30_000) { p.isPlaying }
                shell("input keyevent KEYCODE_HOME")
                waitForForeground(true, 10_000)
                Thread.sleep(5_000)

                // 1. Pause: the foreground ends within ~70 s, and only once deep sleep has released the engine.
                instrumentation.runOnMainSync { p.pause() }
                waitFor("paused", 10_000) { !p.isPlaying }
                val paused = onMain { p.currentPosition }
                val pausedAt = System.nanoTime()
                waitForForeground(false, pastGraceMs)
                val droppedAfterMs = (System.nanoTime() - pausedAt) / 1_000_000
                assertTrue("foreground dropped before the grace (${droppedAfterMs} ms)", droppedAfterMs >= BackgroundWorkPolicy.DEEP_SLEEP_GRACE_MS - 1_000)
                waitFor("engine released by deep sleep", 5_000) { io.github.segno_app.android.playback.AudioDetailsHub.snapshot()?.engine == null }
                android.util.Log.i("Bat6DeepSleep", "foreground dropped ${droppedAfterMs} ms after the pause; notification=${mediaNotificationPosted()}")
                val streamsAsleep = server.segnoMedia.requests.count { it.kind == "stream" }

                // 2. Media key Play: plays within 5 s at the paused position, foreground again.
                shell("cmd media_session dispatch play")
                waitFor("playing after the media key", 5_000) { p.isPlaying && p.currentPosition > 0 }
                val resumed = onMain { p.currentPosition }
                assertTrue("resumed at $resumed, paused at $paused", kotlin.math.abs(resumed - paused) <= 1_000)
                waitForForeground(true, 5_000)
                android.util.Log.i("Bat6DeepSleep", "stream requests: asleep=$streamsAsleep after play=${server.segnoMedia.requests.count { it.kind == "stream" }}")

                // 3. A call-like transient focus loss for 70 s: resumes afterwards, foreground again.
                Thread.sleep(3_000)
                assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(call))
                waitFor("suspended by the call", 10_000) { !p.isPlaying }
                // The service stays foreground through the whole hold (the real evidence on a normal build,
                // where instrumentation's background-start exemption does not apply).
                val holdUntil = System.nanoTime() + pastGraceMs * 1_000_000
                var checks = 0
                while (System.nanoTime() < holdUntil && checks++ < 100) {
                    assertTrue("foreground during the call, check $checks", serviceForeground())
                    Thread.sleep(5_000)
                }
                assertTrue("foreground at the end of the call", serviceForeground())
                audio.abandonAudioFocusRequest(call)
                waitFor("resumed after the call", 10_000) { p.isPlaying }
                waitForForeground(true, 10_000)
            } finally {
                audio.abandonAudioFocusRequest(call)
                instrumentation.runOnMainSync { player?.clearMediaItems(); connection?.close() }
                context.stopService(Intent(context, PlaybackService::class.java))
                runBlocking { app.sessions.signOut() }
            }
        }
    }
}
