package io.github.segno_app.android

import android.content.Intent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.core.cache.KeptItem
import io.github.segno_app.core.cache.KeptTrack
import io.github.segno_app.core.cache.SongFormat
import io.github.segno_app.core.testing.FakeSegnoServer
import io.github.segno_app.core.testing.SyntheticLibrary
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * OF-1e on the device (fake servers only): keep an album on account A, sign out, sign in as A again (still kept, nothing
 * downloaded), then sign in as B (A's storage gone, B works). The sign-out dialog is captured without and with kept music.
 * With `-e of1eBefore true` (a build of main) only the two dialog captures run.
 */
class Of1eAccountStorageDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    private val root get() = context.noBackupFilesDir
    private val album = SyntheticLibrary.albums.first()

    private fun eventually(message: String, timeoutMs: Long = 30_000, check: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            var ok = false
            instrumentation.runOnMainSync { ok = check() }
            if (ok) return
            Thread.sleep(100)
        }
        fail("Timed out: $message")
    }
    private fun waitTag(tag: String) = compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    /** SG-1: the account folders are `music/<accountKey>`, `(server.id, user.id)` hashed (SG-5e). */
    private fun key(server: FakeSegnoServer) = io.github.segno_app.core.segno.SegnoAccount.key(server.serverId, server.userId)
    private fun login(server: FakeSegnoServer) {
        assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", server.password) })
        eventually("library of the new account") { app.offlineLibrary.value?.cache?.directory?.name == key(server) }
    }
    private fun keepAlbum() {
        val library = app.offlineLibrary.value!!
        val result = runBlocking { library.add(KeptItem("album/${album.id}", album.tracks.map { KeptTrack(it.id, SongFormat("flac", 900, 2)) })) }
        assertTrue("$result", result is io.github.segno_app.core.cache.AddResult.Started)
        eventually("album kept offline", 60_000) { album.tracks.all { library.cache.contains(it.id) } }
    }
    private fun openSignOutDialog() {
        // PF-11e: Sign out lives in Settings' Account card (after a Cancel the test is still on Settings).
        if (compose.onAllNodesWithTag("settingsSignOut").fetchSemanticsNodes().isEmpty()) compose.onNodeWithTag("homeSettings").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("settingsSignOut").performScrollTo().performClick()
        compose.waitForIdle()
    }
    private fun cancelDialog() { compose.onNodeWithText("Cancel").performClick(); compose.waitForIdle() }
    private fun accountFiles(key: String) = listOf("music/$key", "library/$key").map { File(root, it) }

    @Test(timeout = 240_000) fun keptMusicFollowsTheAccount() {
        Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = Level.OFF
        val before = InstrumentationRegistry.getArguments().getString("of1eBefore") == "true"
        runBlocking { app.sessions.signOut() }
        FakeSegnoServer().use { a -> FakeSegnoServer().use { b ->
            try {
                // A, nothing kept: the dialog as before.
                login(a)
                waitTag("home")
                openSignOutDialog()
                deviceSnapshot(context, "dialog-nothing-kept.png")
                if (!before) compose.onAllNodesWithTag("signOutKeptNote").assertCountEquals(0)
                cancelDialog()

                // A keeps an album ("As long as possible" is the default Kept setting): the extra line.
                keepAlbum()
                openSignOutDialog()
                deviceSnapshot(context, "dialog-kept.png")
                if (before) { cancelDialog(); return }
                compose.onNodeWithTag("signOutKeptNote").assertIsDisplayed()
                compose.onAllNodesWithTag("signOutOfflineNote").assertCountEquals(0)
                // The dialog's own button signs out (the Account card's row has the same label).
                compose.onAllNodesWithText("Sign out").onLast().performClick()
                waitTag("signIn")
                assertTrue("sign-out deletes nothing", accountFiles(key(a)).first().isDirectory)

                // A again: the same storage, nothing downloaded again.
                a.segnoMedia.requests.clear()
                login(a)
                val again = app.offlineLibrary.value!!
                eventually("a maintenance pass ran") { again.maintenanceRuns.value > 0 && !again.downloads.value.active }
                assertTrue(again.items.value.any { it.key == "album/${album.id}" })
                assertTrue(album.tracks.all { again.cache.contains(it.id) })
                val transfers = a.segnoMedia.requests.count { it.kind == "stream" || it.kind == "download" }
                assertEquals("nothing downloaded again", 0, transfers)
                eventually("A's library.db is open") { File(root, "library/${key(a)}/library.db").isFile }

                // B: everything of A is gone before B writes anything; B works.
                runBlocking { app.sessions.signOut() }
                waitTag("signIn")
                login(b)
                for (file in accountFiles(key(a))) assertFalse("${file.parentFile?.name} of A is gone", file.exists())
                keepAlbum()
                assertEquals(key(b), app.trackCache?.directory?.name)
                assertTrue(app.offlineLibrary.value!!.items.value.any { it.key == "album/${album.id}" })
                assertFalse(app.accountStorage.pending())
            } finally {
                instrumentation.runOnMainSync { context.stopService(Intent(context, PlaybackService::class.java)) }
                runBlocking { app.sessions.signOut() }
            }
        } }
    }
}
