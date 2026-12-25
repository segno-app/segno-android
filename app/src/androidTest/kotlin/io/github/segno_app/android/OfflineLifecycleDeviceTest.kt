package io.github.segno_app.android

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.*
import io.github.segno_app.core.cache.*
import io.github.segno_app.core.playback.*
import io.github.segno_app.core.model.*
import io.github.segno_app.core.testing.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Bounded synthetic lifecycle checks; no real account or the owner's installed app package. */
class OfflineLifecycleDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    private fun eventually(check: () -> Boolean) {
        repeat(200) {
            var ok = false
            instrumentation.runOnMainSync { ok = check() }
            if (ok) return
            Thread.sleep(100)
        }
        fail("Lifecycle condition timed out")
    }
    /** The music folder is the Segno account key `(server.id, user.id)`. */
    private fun login(server: FakeSegnoServer) {
        val previous = app.offlineLibrary.value
        assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", server.password) })
        eventually { app.offlineLibrary.value !== previous &&
            app.offlineLibrary.value?.cache?.directory?.name == (app.sessions.state.value as? io.github.segno_app.android.session.SessionState.Connected)?.session?.accountKey }
    }
    private fun cleanup() {
        PlaybackDiagnostics.controllerCreated = null
        instrumentation.runOnMainSync { context.stopService(Intent(context, PlaybackService::class.java)) }
        runBlocking { app.sessions.signOut() }
    }
    private fun keep(key: String, vararg ids: String) {
        val result = runBlocking { app.offlineLibrary.value!!.add(KeptItem(key, ids.map { KeptTrack(it, SongFormat("flac", 900, 2)) })) }
        assertTrue("$result", result is AddResult.Started)
    }

    @Test fun serviceRestartRetainsSavedWindowUntilRestorationAndPublishesPermanentWaveform() {
        cleanup()
        FakeSegnoServer().use { server ->
            var connection: PlaybackConnection? = null
            lateinit var player: androidx.media3.session.MediaController
            // The kept song's waveform comes from Segno (`POST /batch/waveforms`, §6.6).
            server.segnoMedia.waveforms = mapOf("track-2" to WaveformStore.encode(List(200) { (it % 50) / 60f }))
            try {
                login(server)
                val cache = app.trackCache!!
                val key = TrackKey("track-1", StreamFormat.RAW)
                cache.pin(listOf("track-1"))
                // A copy with its hash, else the reconcile after the first sync evicts it.
                val first = SyntheticLibrary.albums.first().tracks.first()
                cache.begin(key)!!.use { it.output.write(first.bytes("raw")); it.commit(contentHash = server.segnoMedia.contentHash(first)) }
                // No server queue: a real service creation starts with an empty controller; the window's file stays.
                instrumentation.runOnMainSync { connection = PlaybackConnection(context) }
                player = connection!!.controller.get(15, TimeUnit.SECONDS)
                Thread.sleep(1500)
                assertNotNull("Startup evicted saved playback audio", cache.resolve("track-1"))
                instrumentation.runOnMainSync {
                    player.setMediaItem(SegnoPlayer.mediaItem(QueueEntry("track-1", durationMs = 2000)))
                    player.prepare(); player.pause()
                }
                eventually { player.mediaItemCount == 1 }
                assertNotNull(cache.resolve("track-1"))
                keep("album:waveform", "track-2")
                eventually { app.offlineLibrary.value!!.cache.resolve("track-2") != null }
                instrumentation.runOnMainSync {
                    player.setMediaItem(SegnoPlayer.mediaItem(QueueEntry("track-2", durationMs = 2000)))
                    player.prepare(); player.pause()
                }
                // BAT-1b: paused, waveforms and session extras are prepared only for a started UI; any activity of the app counts.
                androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use {
                    eventually { app.offlineLibrary.value!!.cache.waveform("track-2") != null }
                    eventually { player.sessionExtras.getString("waveformSongId") == "track-2" && player.sessionExtras.getFloatArray("waveform")?.size == 200 }
                }
                instrumentation.runOnMainSync {
                    player.setMediaItem(SegnoPlayer.mediaItem(QueueEntry("track-1", durationMs = 2000)))
                    player.prepare(); player.pause()
                }
                eventually { cache.resolve("track-1") != null }
                instrumentation.runOnMainSync { connection!!.close(); connection = null; context.stopService(Intent(context, PlaybackService::class.java)) }
                Thread.sleep(500)
                // The restart keeps the saved window, also once the restoration is done: online that is Segno's live
                // queue (ADR-017), the track-1 the last load left there, shown again.
                instrumentation.runOnMainSync { connection = PlaybackConnection(context) }
                player = connection!!.controller.get(15, TimeUnit.SECONDS)
                Thread.sleep(1500)
                assertNotNull("Service restart evicted saved window", cache.resolve("track-1"))
                eventually { player.mediaItemCount == 1 && player.currentMediaItem?.mediaId == "song/track-1" }
                assertNotNull("the window still there once the restoration is done", cache.resolve("track-1"))
                assertNotNull(app.offlineLibrary.value!!.cache.waveform("track-2"))
            } finally {
                instrumentation.runOnMainSync { connection?.close() }
                cleanup()
            }
        }
    }
}
