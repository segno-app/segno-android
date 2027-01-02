package io.github.segno_app.android

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.*
import io.github.segno_app.core.cache.*
import io.github.segno_app.core.playback.*
import io.github.segno_app.core.testing.FakeFreeSpace
import io.github.segno_app.core.testing.FakeSegnoServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * CA-2 on the device, on the on-device fake server: the one cache through the real UI, service and storage.
 * Free space is a fake phone ([FakeFreeSpace]) so the space rules don't depend on the emulator's disk.
 */
class Ca2DeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    private val GiB = 1L shl 30
    private fun tag(name: String) = compose.waitUntil(20_000) { compose.onAllNodesWithTag(name).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
    private fun text(value: String, timeout: Long = 20_000) = compose.waitUntil(timeout) {
        compose.onAllNodesWithText(value, substring = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
    /** Polls on the main thread without waiting for Compose to idle (playback animates the mini player). */
    private fun eventually(check: () -> Boolean) {
        repeat(250) {
            var ok = false
            instrumentation.runOnMainSync { ok = check() }
            if (ok) return
            Thread.sleep(100)
        }
        fail("Condition timed out")
    }
    /** Airplane mode is a device-wide setting: opt-in, test emulators only; [finish] restores the recorded value. */
    private fun airplane(enabled: Boolean) = SystemSettings.setAirplaneMode(enabled)
    /** The add answers asynchronously; it never asks about the network. */
    private fun awaitAdd(done: () -> Boolean) = compose.waitUntil(15_000) { done() }
    /** Adds download only on proper Wi-Fi: fail fast instead of waiting for downloads that can't start. */
    private fun requireWifiForAdds() {
        val state = app.network.state.value
        assertTrue("CA-2 add downloads need the emulator on unmetered Wi-Fi: ${state}", CacheFormatPolicy.addsDownload(state))
    }
    private fun shown(value: String) = compose.onAllNodesWithText(value, substring = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    private fun dump(core: PlaybackController?) {
        val cache = app.trackCache
        android.util.Log.i("CA2", "state: status=${core?.status} source=${core?.state?.value?.currentOccurrence?.item?.source} " +
            "index=${core?.state?.value?.currentIndex} records=${cache?.records()?.map { it.songId to it.kind }} " +
            "sets=${cache?.addedSets?.map { it.key }} reachable=${app.offlineLibrary.value?.serverReachable?.value}")
    }
    /** What an add keeps: adds download only on proper Wi-Fi (network only, CA-3 §4). */
    private fun expectedFormat(): StreamFormat = CacheFormatPolicy.fetchFormat(CacheFormatPolicy.ADD_NETWORK, SongFormat("flac"))
    private fun fakePhone(free: Long = 64 * GiB) = FakeFreeSpace(File(context.noBackupFilesDir, "music"), 1024 * GiB).also {
        it.setFree(free); app.freeSpaceOverride = it
    }
    private fun start(server: FakeSegnoServer) {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        compose.runOnIdle { compose.activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        val previous = app.offlineLibrary.value
        assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", server.password) })
        // The music folder is the Segno account key.
        eventually { app.offlineLibrary.value.let { it != null && it !== previous } &&
            app.trackCache?.directory?.name == (app.sessions.state.value as? io.github.segno_app.android.session.SessionState.Connected)?.session?.accountKey }
    }
    private fun finish() {
        SystemSettings.restoreAll()
        PlaybackDiagnostics.controllerCreated = null
        context.stopService(Intent(context, PlaybackService::class.java))
        runBlocking { app.sessions.signOut() }
        app.freeSpaceOverride = null
    }

    @Test(timeout = 180_000) fun keepAlbumOfflinePlaysInAirplaneModeAndSwitchingOffKeepsTheFiles() {
        SystemSettings.assumeAllowed("keepAlbumOfflinePlaysInAirplaneMode (toggles airplane mode)")
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        lateinit var core: PlaybackController
        PlaybackDiagnostics.controllerCreated = { core = it }
        var connection: PlaybackConnection? = null
        fakePhone()
        FakeSegnoServer().use { server ->
            try {
                start(server)
                requireWifiForAdds()
                tag("album-album-1")
                compose.onNodeWithTag("album-album-1").performClick()
                tag("playAlbum")
                compose.onNodeWithContentDescription("Album actions").performClick()
                compose.onNodeWithTag("menuKeepOffline").performClick()
                awaitAdd { app.offlineLibrary.value!!.items.value.any { it.key == "album/album-1" } }
                // CA-3 default: kept music has no date. PF-10a: "as long as possible" shows no line; the switch is on.
                compose.onNodeWithTag("menuKeepOffline").assertIsOn()
                // Wait for the download to finish first: while it runs the line reads "Queued" / "Downloading n of 2".
                eventually {
                    val lib = app.offlineLibrary.value!!
                    lib.status("album/album-1", listOf("track-1", "track-2")).let { it.added && it.complete } && lib.downloads.value.pending == 0
                }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("keepOfflineLine", useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() }
                compose.onAllNodesWithTag("keepOfflineLine", useUnmergedTree = true).assertCountEquals(0)
                // Back closes the sheet.
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("albumSheet").fetchSemanticsNodes().isEmpty() }
                compose.waitForIdle()
                deviceSnapshot(context, "ca-2-available.png")
                val cache = app.trackCache!!
                val expected = expectedFormat()
                for (id in listOf("track-1", "track-2")) assertEquals(id, expected, cache.kind(id))
                val status = app.offlineLibrary.value!!.status("album/album-1", listOf("track-1", "track-2"))
                assertTrue(status.added && status.complete)
                assertTrue("CA-3 default: kept, no date", status.untilSpaceRunsLow)
                airplane(true); server.goOffline()
                compose.runOnIdle { connection = PlaybackConnection(context) }
                connection!!.controller.get(15, TimeUnit.SECONDS)
                compose.onNodeWithTag("playAlbum").performClick()
                // Plays from the cache.
                eventually { core.state.value.currentOccurrence?.item?.source is TrackSource.CachedFile }
                eventually { core.status == "Finished" }
                assertNotNull("Played tracks record when they became current", cache.record("track-1")!!.lastPlayedAt)
                airplane(false); server.goOnline()
                // KO-2: the sheet's switch off removes the set without asking; nothing is deleted (the tracks follow
                // the played rules again).
                compose.onNodeWithContentDescription("Album actions").performClick()
                compose.onNodeWithTag("menuKeepOffline").performClick()
                eventually { app.offlineLibrary.value!!.items.value.none { it.key == "album/album-1" } }
                compose.waitForIdle()
                deviceSnapshot(context, "ko-2-sheet-switch-off.png")
                assertTrue(compose.onAllNodesWithTag("deleteNowConfirm").fetchSemanticsNodes().isEmpty())
                assertTrue("Switching off deletes nothing", cache.contains("track-1") && cache.contains("track-2"))
            } catch (error: Throwable) {
                dump(runCatching { core }.getOrNull()); deviceSnapshot(context, "ca-2-failure-at-source.png"); throw error
            } finally {
                server.goOnline()
                compose.runOnIdle { connection?.close() }
                finish()
            }
        }
    }

    @Test(timeout = 150_000) fun anAddThatNeedsRoomAsksMakeRoomAndDeletesTheOldestMusic() {
        runBlocking { app.sessions.signOut() }
        val space = fakePhone()
        FakeSegnoServer().use { server ->
            try {
                // The older listening is in the index (in album-2), so the reconcile keeps its copies.
                server.segnoMedia.overrideAlbum = "album-2"
                server.segnoMedia.originalOverrides = listOf("old-1", "old-2").associateWith { "fLaC".toByteArray() to "audio/flac" }
                start(server); requireWifiForAdds()
                val cache = app.trackCache!!
                awaitIndex(app)
                val songs = runBlocking { io.github.segno_app.core.library.IndexTreeSource(checkNotNull(app.library)).getAlbum("album-1") }.songs
                // A phone with little space; what album-1 needs there (CA-3: originals on Wi-Fi whatever the space).
                space.setFree(app.cacheSettings.policy.value.keepFreeBytes + 1)
                val need = runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    cache.planAdd(KeptItem("album/album-1", songs.map(KeptTrack::from)), app.network.state.value).needBytes } }
                assertTrue(need > 0)
                // Older listening, dated before the add, big enough that deleting it makes room.
                for (id in listOf("old-1", "old-2")) plantCopy(cache, TrackKey(id, StreamFormat.RAW), "fLaC".toByteArray() + ByteArray(need.toInt()), app.library)
                space.setFree(app.cacheSettings.policy.value.keepFreeBytes + need / 2)
                tag("album-album-1")
                compose.onNodeWithTag("album-album-1").performClick()
                tag("playAlbum")
                compose.onNodeWithContentDescription("Album actions").performClick()
                compose.onNodeWithTag("menuKeepOffline").performClick()
                awaitAdd { shown("Make room?") }
                text("Make room?"); text("MB of music, other music first")
                compose.waitForIdle()
                deviceSnapshot(context, "ca-2-make-room.png")
                assertTrue("Asking deletes nothing", cache.contains("old-1") && cache.contains("old-2"))
                compose.onNodeWithTag("makeRoomConfirm").performClick()
                eventually { !cache.contains("old-1") }
                compose.waitUntil(30_000) { app.offlineLibrary.value!!.status("album/album-1", listOf("track-1", "track-2")).let { it.added && it.complete } }
                compose.onNodeWithTag("menuKeepOffline").assertIsOn()
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                assertTrue(cache.contains("track-1") && cache.contains("track-2"))
                assertTrue("At or above Keep free space", space.allocatableBytes() >= app.cacheSettings.policy.value.keepFreeBytes)
            } catch (error: Throwable) {
                dump(null); android.util.Log.i("CA2", "free=${space.allocatableBytes()}"); deviceSnapshot(context, "ca-2-failure-at-source.png"); throw error
            } finally { finish() }
        }
    }

    @Test(timeout = 120_000) fun readAheadFilesStayAfterTheWindowMovesOnAndKeepQueueOfflineKeepsTheRest() {
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        fakePhone()
        var connection: PlaybackConnection? = null
        FakeSegnoServer().use { server ->
            val window = (0..9).map { "ca2-window-$it" }
            // Segno rows and track-1 media for the generated songs.
            server.segnoMedia.generatedSongs = window.mapIndexed { i, id -> io.github.segno_app.core.testing.FakeSegnoMedia.GeneratedSong(id, "album-1", 10 + i) }
            try {
                start(server); requireWifiForAdds()
                runBlocking { app.cacheSettings.setTracksAhead(2) }
                compose.runOnIdle { connection = PlaybackConnection(context) }
                val player = connection!!.controller.get(15, TimeUnit.SECONDS)
                // ReadAheadRest only reads ahead while playing (never while paused); start playing, move the window, then pause.
                compose.runOnIdle {
                    player.setMediaItems(window.map { SegnoPlayer.mediaItem(QueueEntry(it, durationMs = 2_000, formatName = "FLAC")) })
                    player.prepare(); player.play()
                }
                val cache = app.trackCache!!
                eventually { window.take(3).all { cache.contains(it) } }
                instrumentation.runOnMainSync { player.seekTo(5, 0) }
                eventually { window.subList(5, 8).all { cache.contains(it) } }
                instrumentation.runOnMainSync { player.pause() }
                assertTrue("Files no longer go when they leave the window", window.take(3).all { cache.contains(it) })
                assertFalse(cache.contains(window[9]))
                // "Download whole queue": a one-shot read-ahead of the whole queue, no kept set.
                val host = app.offlineLibrary.value!!
                runBlocking { host.downloadQueue(window.map { KeptTrack.from(QueueEntry(it, durationMs = 2_000)) }) }
                eventually { window.all { cache.contains(it) } }
                eventually { host.downloads.value.queue == null }
                assertTrue(host.items.value.none { it.key.startsWith("queue/") })
            } finally {
                runBlocking { app.cacheSettings.setTracksAhead(4) }
                compose.runOnIdle { connection?.close() }
                finish()
            }
        }
    }
}
