package io.github.segno_app.android

import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Intent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.*
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.cache.DownloadJobService
import io.github.segno_app.android.cache.DownloadJobs
import io.github.segno_app.android.cache.DownloadNotifications
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.core.cache.CacheFormatPolicy
import io.github.segno_app.core.cache.KeptItem
import io.github.segno_app.core.cache.KeptTrack
import io.github.segno_app.core.cache.SongFormat
import io.github.segno_app.core.cache.TrackMeta
import io.github.segno_app.core.testing.FakeSegnoServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * DL-1: kept-set downloads run as a user-initiated data transfer job with one notification ("Downloading 2 of 3", the
 * current album, Cancel); nothing is scheduled or shown while idle. Synthetic library and fake names only.
 */
class Dl1DeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    /** The download job is waiting to start. */
    private fun scheduled() = context.getSystemService(JobScheduler::class.java)?.getPendingJob(DownloadJobs.JOB_ID) != null
    private val app get() = context.applicationContext as SegnoApp
    private val notifications get() = context.getSystemService(NotificationManager::class.java)
    private val jobs get() = context.getSystemService(JobScheduler::class.java)
    private fun ours() = notifications.activeNotifications.firstOrNull { it.id == DownloadNotifications.ID }?.notification
    private fun eventually(what: String, timeout: Long = 30_000, check: () -> Boolean) {
        val until = System.nanoTime() + timeout * 1_000_000
        while (!check()) { assertTrue("Timed out: $what", System.nanoTime() < until); Thread.sleep(100) }
    }
    /** The Segno media transfers so far (`/songs/<id>/stream` and `/download`). */
    private fun transfers(server: FakeSegnoServer) = server.segnoMedia.requests.count { it.kind == "stream" || it.kind == "download" }
    private fun track(id: String, album: String) = KeptTrack(id, SongFormat("flac", 900, 2), TrackMeta(id, "Synthetic Artist", album))
    private val older = KeptItem("album/album-1", listOf(track("track-1", "Continuous Signal"), track("track-2", "Continuous Signal")), "Continuous Signal")
    private val newer = KeptItem("album/album-2", listOf(track("track-3", "Colour Study")), "Colour Study")

    /**
     * A phone with room: the secondary has about 2 GB free, below the music cache's keep-free line, so the cache would
     * refuse these downloads there and the job never runs.
     */
    private fun roomyPhone() {
        io.github.segno_app.core.testing.FakeFreeSpace(java.io.File(context.noBackupFilesDir, "music"), 1024L shl 30).also { it.setFree(64L shl 30); app.freeSpaceOverride = it }
    }

    private fun session(block: (FakeSegnoServer) -> Unit) {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        assertTrue("Downloads need the emulator on unmetered Wi-Fi", CacheFormatPolicy.addsDownload(app.network.state.value))
        FakeSegnoServer().use { server ->
            try {
                roomyPhone()
                assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", "synthetic-password") })
                compose.waitUntil(20_000) { compose.onAllNodesWithTag("album-album-1").fetchSemanticsNodes().isNotEmpty() }
                val host = app.offlineLibrary.value!!
                // A clean start: nothing kept from an earlier run.
                runBlocking { for (key in listOf(older.key, newer.key)) host.stopKeeping(key) }
                host.cache.deleteNow(null, listOf("track-1", "track-2", "track-3"))
                block(server)
            } finally {
                runCatching { runBlocking { app.offlineLibrary.value?.cancelDownloads() } }
                runCatching { runBlocking { for (key in listOf(older.key, newer.key)) app.offlineLibrary.value?.stopKeeping(key) } }
                runBlocking { app.sessions.signOut() }
                app.freeSpaceOverride = null
                instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
                instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
            }
        }
    }

    @Test(timeout = 240_000) fun oneNotificationShowsTheTotalAndTheCurrentAlbumAndCancelStopsIt() = session { server ->
        val host = app.offlineLibrary.value!!
        eventually("idle: no notification, no job") { ours() == null && !scheduled() }
        server.segnoMedia.throttleBytes = 2_048
        runBlocking { host.add(older); host.add(newer) }
        eventually("the job runs") { DownloadJobService.running.value }
        assertNotNull("A user-initiated job", jobs.getPendingJob(DownloadJobs.JOB_ID)?.takeIf { it.isUserInitiated })
        eventually("the notification names the total and the newest album") {
            ours()?.extras?.let { it.getCharSequence("android.title")?.toString()?.endsWith(" of 3") == true && it.getCharSequence("android.text")?.toString() == "Colour Study" } == true
        }
        val notification = ours()!!
        assertEquals(DownloadNotifications.CHANNEL, notification.channelId)
        assertEquals(NotificationManager.IMPORTANCE_LOW, notifications.getNotificationChannel(DownloadNotifications.CHANNEL).importance)
        assertTrue("Ongoing", notification.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("Cancel", notification.actions.single().title.toString())
        assertEquals(3, notification.extras.getInt("android.progressMax"))
        // Cancel: the pending downloads stop; what is on the phone stays; incomplete sets lose their mark.
        notification.actions.single().actionIntent.send()
        eventually("cancelled") { !host.downloads.value.active }
        eventually("notification gone") { ours() == null }
        eventually("job gone") { !scheduled() && !DownloadJobService.running.value }
        assertKeptOnlyIfComplete(host)
        server.segnoMedia.throttleBytes = 0
        val requests = transfers(server)
        Thread.sleep(2_000)
        assertEquals("Nothing downloads after Cancel", requests, transfers(server))
    }

    /** PF-10c: after Cancel a set that is not complete looks not kept and so is not kept (its mark is dropped, its tracks stay as ordinary music). */
    private fun assertKeptOnlyIfComplete(host: io.github.segno_app.android.cache.OfflineLibrary) {
        for (set in host.items.value) assertTrue("${set.key} still marked but incomplete", host.status(set.key, set.trackIds).complete)
        for (set in listOf(older, newer)) if (host.items.value.none { it.key == set.key })
            assertFalse("${set.key} dropped: not added", host.status(set.key, set.trackIds).added)
    }

    /**
     * SD-1: the item sheet has no "Stop all downloads" any more, also while downloads run. Without the notification (and
     * its Cancel) the user stops them by switching Prefer offline off for each set; no job stays scheduled for work that is gone.
     */
    @Test(timeout = 240_000) fun switchingEachSetOffStopsTheDownloadsWithoutTheNotification() = session { server ->
        val host = app.offlineLibrary.value!!
        server.segnoMedia.throttleBytes = 2_048
        runBlocking { host.add(older); host.add(newer) }
        eventually("downloading") { host.downloads.value.active }
        // With the notification permission denied the downloads still run (and nothing is posted).
        if (!notifications.areNotificationsEnabled()) assertNull(ours())
        for (set in listOf(older, newer)) {
            compose.onNodeWithTag(set.key.replace('/', '-')).performTouchInput { longClick() }
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("menuKeepOffline").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
            assertTrue("Still downloading while the sheet shows", host.downloads.value.active)
            assertTrue("No Stop all downloads in the sheet",
                compose.onAllNodesWithTag("stopDownloads").fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty())
            compose.onAllNodesWithText("Stop all downloads").assertCountEquals(0)
            compose.onNodeWithTag("menuKeepOffline").assertIsOn().performClick()
            eventually("${set.key} switched off") { host.items.value.none { it.key == set.key } }
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("menuKeepOffline").fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() }
        }
        eventually("stopped") { !host.downloads.value.active }
        eventually("no job, no notification") { !scheduled() && !DownloadJobService.running.value && ours() == null }
        server.segnoMedia.throttleBytes = 0
        val requests = transfers(server)
        Thread.sleep(2_000)
        assertEquals("Nothing downloads after switching off", requests, transfers(server))
    }

    /** The system stops the job in the background: the transfers stop with it (JobService contract); pending work is kept. */
    @Test(timeout = 240_000) fun aJobStoppedBySystemStopsTheTransfers() {
        val role = InstrumentationRegistry.getArguments().getString("segnoTargetRole")
        assumeTrue("Stopping jobs by shell only on a test role", role == "secondary" || role == "tertiary" || role == "quaternary")
        session { server ->
            val host = app.offlineLibrary.value!!
            server.segnoMedia.throttleBytes = 1_024
            runBlocking { host.add(older); host.add(newer) }
            eventually("the job runs") { DownloadJobService.running.value }
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
            eventually("downloading") { transfers(server) >= 1 }
            instrumentation.uiAutomation.executeShellCommand("cmd jobscheduler stop " + context.packageName + " " + DownloadJobs.JOB_ID).close()
            eventually("the job stopped") { !DownloadJobService.running.value }
            eventually("transfers are held") { host.downloads.value.paused }
            Thread.sleep(500)
            val requests = transfers(server)
            Thread.sleep(2_500)
            assertEquals("No transfer after the job stopped", requests, transfers(server))
            assertTrue("Pending work is kept", host.downloads.value.active)
        }
    }

    /** Screen off with the app in the background: the job completes the run (test role only), then nothing stays. */
    @Test(timeout = 240_000) fun aBackgroundRunWithTheScreenOffCompletes() {
        val role = InstrumentationRegistry.getArguments().getString("segnoTargetRole")
        assumeTrue("Screen-off runs only on a test role", role == "secondary" || role == "tertiary" || role == "quaternary")
        session { server ->
            val host = app.offlineLibrary.value!!
            server.segnoMedia.throttleBytes = 8_192
            runBlocking { host.add(older); host.add(newer) }
            eventually("the job runs") { DownloadJobService.running.value }
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_SLEEP").close()
            eventually("all three tracks stored in the background", 180_000) {
                listOf("track-1", "track-2", "track-3").all { app.trackCache!!.contains(it) }
            }
            eventually("the job ended") { !DownloadJobService.running.value && !scheduled() }
            eventually("no notification when idle") { ours() == null }
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_WAKEUP").close()
        }
    }
}
