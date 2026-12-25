package io.github.segno_app.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.session.*
import io.github.segno_app.core.testing.FakeSegnoServer
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Run twice, with a force-stop between phases, to exercise a real process relaunch. */
class SignOutDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun waitTag(tag: String) = compose.waitUntil(20_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    @Test(timeout = 120_000) fun signOutThenRelaunchStaysOnLogin() {
        val repository = (context.applicationContext as SegnoApp).sessions
        if (InstrumentationRegistry.getArguments().getString("m1SignoutRelaunch") == "true") {
            waitTag("signIn")
            runBlocking { assertNull(CredentialStore(context).read()) }
            assertSame(SessionState.SignedOut, repository.state.value)
            compose.onNodeWithTag("signIn").assertExists()
            return
        }
        Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = Level.OFF
        runBlocking { repository.signOut() }
        waitTag("server")
        FakeSegnoServer().use { server ->
            agreePlainHttp(server.baseUrl) // LG-3: not about the notice
            compose.onNodeWithTag("server").performTextReplacement(server.baseUrl)
            compose.onNodeWithTag("username").performTextReplacement("synthetic")
            compose.onNodeWithTag("password").performTextReplacement("synthetic-password")
            compose.onNodeWithTag("signIn").performScrollTo().performClick()
            waitTag("home")
            waitTag("album-album-1")
            compose.onNodeWithTag("album-album-1").performClick()
            waitTag("playAlbum")
            compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("playAlbum") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("playAlbum").performClick()
            // The mini player merges its children's semantics: the title is only in the unmerged tree.
            compose.waitUntil(20_000) { compose.onAllNodesWithTag("miniTitle", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription("Back").performClick()
            lateinit var connection: io.github.segno_app.android.playback.PlaybackConnection
            compose.runOnIdle { connection = io.github.segno_app.android.playback.PlaybackConnection(context) }
            val player = connection.controller.get(15, java.util.concurrent.TimeUnit.SECONDS)
            try {
                // PF-11e: Sign out lives in Settings' Account card.
                compose.onNodeWithTag("homeSettings").performClick()
                waitTag("settings")
                deviceSnapshot(context, "m1-signout-menu.png")
                compose.onNodeWithTag("settingsSignOut").performScrollTo().performClick()
                compose.waitForIdle()
                deviceSnapshot(context, "m1-signout-confirm.png")
                compose.onAllNodesWithText("Sign out").onLast().performClick()
                waitTag("signIn")
                assertFalse(File(context.noBackupFilesDir, "credentials.bin").exists())
                compose.waitUntil(15_000) {
                    var stopped = false
                    compose.runOnIdle { stopped = !player.isPlaying && player.mediaItemCount == 0 }
                    stopped
                }
            } finally { compose.runOnIdle { connection.close() } }
        }
    }
}
