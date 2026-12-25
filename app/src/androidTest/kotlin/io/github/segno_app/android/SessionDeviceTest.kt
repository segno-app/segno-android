package io.github.segno_app.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.session.*
import io.github.segno_app.core.testing.FakeSegnoServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger

class SessionDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val repository get() = (context.applicationContext as SegnoApp).sessions
    private fun waitForTag(tag: String) {
        compose.waitUntil(15_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun waitForText(text: String) {
        compose.waitUntil(15_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }
    /**
     * §12.2: a refused token keeps the shell and opens the re-login sheet; "Not now" leaves the banner; a sign-out clears
     * the store and shows the sign-in screen (§12.1). The app saves no password (the token store is CredentialStoreReadTest's).
     */
    @Test fun aRefusedTokenOpensTheReloginSheetAndASignOutShowsTheSignInScreen() {
        Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = Level.OFF
        runBlocking { repository.signOut() }
        FakeSegnoServer().use { server ->
            runBlocking {
                assertNull(repository.login(server.baseUrl, "synthetic", "synthetic-password"))
                assertTrue(File(context.noBackupFilesDir, "credentials.bin").exists())
                val connected = repository.state.value as SessionState.Connected
                assertNotNull("the device id of the sign-in answer", connected.session.deviceId)
                repository.segnoUnauthorized(connected.session.token)
            }
            waitForTag("reloginSheet")
            compose.onNodeWithText("The server needs your password again").assertIsDisplayed()
            File(context.getExternalFilesDir(null), "relogin.png").outputStream().use {
                InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            compose.onNodeWithText("Not now · keep browsing").performScrollTo().performClick()
            waitForText("Signed out · Sign in")
            runBlocking { repository.signOut() }
            assertFalse(File(context.noBackupFilesDir, "credentials.bin").exists())
            waitForTag("loginScreen")
        }
    }
    /**
     * The device's network security policy: plain http is allowed for any server (Tailscale/LAN). The
     * restore rules (401 refused, unreachable stays offline) are SessionRepositoryTest's.
     */
    @Test fun cleartextIsPermittedForLanTailscaleAndQaServers() {
        val policy = android.security.NetworkSecurityPolicy.getInstance()
        // The QA-Segno host, read at run time (SegnoQa, `run_instrumentation.py --qa`; absent otherwise).
        val qaHost = SegnoQa.login()?.let { runCatching { java.net.URI(it.url).host }.getOrNull() }
        listOfNotNull("unconfigured.example", "192.0.2.10", "127.0.0.1", qaHost).forEach {
            assertTrue("cleartext to $it", policy.isCleartextTrafficPermitted(it))
        }
    }
}
