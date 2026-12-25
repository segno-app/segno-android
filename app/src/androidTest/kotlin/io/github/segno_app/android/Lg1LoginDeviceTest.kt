package io.github.segno_app.android

import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.testing.FakeSegnoServer
import io.github.segno_app.core.testing.SchemeFrontDoor
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * LG-1 sign-in on the device with the fake server: no-scheme sign-in through the http fallback (the front door keeps
 * https silent), a plain-http port, recent servers, wrong password, autofill content types and the re-login sheet.
 */
class Lg1LoginDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = context.applicationContext as SegnoApp
    private val sessions get() = app.sessions
    private fun waitTag(tag: String, timeout: Long = 30_000) =
        compose.waitUntil(timeout) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    private fun waitText(text: String, timeout: Long = 30_000) =
        compose.waitUntil(timeout) { compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    private fun serverText() = compose.onNodeWithTag("server").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text

    @Before fun setUp() {
        Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = Level.OFF
        runBlocking {
            sessions.signOut()
            app.recentServers.servers.value.forEach { app.recentServers.remove(it.url) }
        }
        waitTag("server")
    }
    @After fun cleanUp() { runBlocking { sessions.signOut() } }

    @Test(timeout = 240_000) fun noSchemeFallsBackToHttpThenRecentServersPrefillAndForget() {
        FakeSegnoServer().use { server ->
            SchemeFrontDoor(server, SchemeFrontDoor.Tls.SILENT).use { door ->
                agreePlainHttp(door.address) // LG-3: not about the notice
                compose.onNodeWithTag("server").performTextReplacement(door.address)
                compose.onNodeWithTag("username").performTextReplacement("synthetic")
                compose.onNodeWithTag("password").performTextReplacement("synthetic-password")
                // Sign in: https gets no answer (handshake timeout), then the unauthenticated http check answers.
                compose.onNodeWithTag("signIn").performScrollTo().performClick()
                waitTag("home", 90_000)
                assertTrue("the https attempt came first", door.tlsConnections.get() >= 1)
                assertTrue("the check is an unauthenticated ping", server.anonymousPings.get() >= 1)
                val connected = sessions.state.value as SessionState.Connected
                assertEquals("http://${door.address}", connected.session.serverUrl)
                compose.waitUntil(10_000) { app.recentServers.servers.value.isNotEmpty() }
                assertEquals(listOf("http://${door.address}"), app.recentServers.servers.value.map { it.url })

                runBlocking { sessions.signOut() }
                waitTag("server")
                // Prefilled with the last server, its scheme dimmed in the prefix slot.
                compose.waitUntil(10_000) { serverText() == door.address }
                compose.onNodeWithText("http://", useUnmergedTree = true).assertExists()
                compose.onNodeWithTag("server").performClick()
                waitTag("recentServers")
                compose.onNodeWithText("RECENT SERVERS").assertIsDisplayed()
                compose.onNodeWithText("Last used").assertIsDisplayed()
                val forget = compose.onNodeWithTag("forgetServer").assertIsDisplayed().fetchSemanticsNode().touchBoundsInRoot
                val minimum = with(compose.density) { 48.dp.toPx() } - 1f
                assertTrue("× has a 48 dp target: ${forget.width} x ${forget.height} px", forget.width >= minimum && forget.height >= minimum)
                compose.onNodeWithContentDescription("Forget ${door.address}").assertExists()
                // LG-2: closing the keyboard clears focus and with it the menu, so the capture keeps the keyboard up.
                lg1Shot("after-5-recent-servers.png")
                compose.onNodeWithTag("forgetServer").performClick()
                compose.waitUntil(10_000) { app.recentServers.servers.value.isEmpty() }
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("recentServers").fetchSemanticsNodes().isEmpty() }
            }
        }
    }

    /** A plain-http port (a server without TLS on its port): https cannot connect, so Sign in uses http. */
    @Test(timeout = 120_000) fun plainHttpPortWithoutSchemeSignsInOverHttp() {
        FakeSegnoServer().use { server ->
            SchemeFrontDoor(server, SchemeFrontDoor.Tls.PLAIN_HTTP).use { door ->
                agreePlainHttp(door.address) // LG-3: not about the notice
                compose.onNodeWithTag("server").performTextReplacement(door.address)
                compose.onNodeWithTag("username").performTextReplacement("synthetic")
                compose.onNodeWithTag("password").performTextReplacement("synthetic-password")
                compose.onNodeWithTag("signIn").performScrollTo().performClick()
                waitTag("home", 60_000)
                assertTrue(door.tlsConnections.get() >= 1)
                assertEquals("http://${door.address}", (sessions.state.value as SessionState.Connected).session.serverUrl)
            }
        }
    }

    @Test(timeout = 120_000) fun wrongPasswordIsInlineAndSignInDoesNotMove() {
        FakeSegnoServer().use { server ->
            agreePlainHttp(server.baseUrl) // LG-3: not about the notice
            compose.onNodeWithTag("server").performTextReplacement(server.baseUrl)
            compose.onNodeWithTag("username").performTextReplacement("synthetic")
            compose.onNodeWithTag("password").performTextReplacement("incorrect-password")
            hideKeyboard()
            val before = compose.onNodeWithTag("signIn").getBoundsInRoot()
            compose.onNodeWithTag("signIn").performClick()
            waitText("Username or password is wrong.")
            hideKeyboard()
            compose.onNodeWithText("Username or password is wrong.").assertIsDisplayed()
            assertEquals("Sign in stays where it was; the form grows upward", before, compose.onNodeWithTag("signIn").getBoundsInRoot())
            lg1Shot("after-8-wrong-password.png")
        }
    }

    @Test(timeout = 120_000) fun autofillContentTypesInTheSemanticsTree() {
        fun type(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentType)
        assertEquals(ContentType.Username, type("username"))
        assertEquals(ContentType.Password, type("password"))
        FakeSegnoServer().use { server ->
            assertNull(runBlocking { sessions.login(server.baseUrl, "synthetic", "synthetic-password") })
            waitTag("home")
            runBlocking { sessions.segnoUnauthorized((sessions.state.value as SessionState.Connected).session.token) }
            waitTag("reloginPassword")
            assertEquals(ContentType.Password, type("reloginPassword"))
        }
    }

    @Test(timeout = 150_000) fun reloginSheetInFlowThenChangeSignsOutAfterConfirmation() {
        FakeSegnoServer().use { server ->
            assertNull(runBlocking { sessions.login(server.baseUrl, "synthetic", "synthetic-password") })
            waitTag("home")
            runBlocking { sessions.segnoUnauthorized((sessions.state.value as SessionState.Connected).session.token) }
            reloginSheetChecks(compose, "after-9-relogin.png")
            compose.onNodeWithText("Change").performClick()
            waitText("Sign out?")
            compose.onAllNodesWithText("Sign out").filterToOne(hasClickAction()).performClick()
            waitTag("server")
            assertTrue(sessions.state.value is SessionState.SignedOut)
        }
    }

    private fun hideKeyboard() {
        compose.activityRule.scenario.onActivity { activity ->
            activity.window.decorView.windowInsetsController?.hide(android.view.WindowInsets.Type.ime())
        }
        compose.waitUntil(10_000) {
            var visible = true
            compose.activityRule.scenario.onActivity { visible = it.window.decorView.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true }
            !visible
        }
        compose.waitForIdle()
        Thread.sleep(500) // the IME animation's last frames
        compose.waitForIdle()
    }
}

/** The re-login sheet's copy and its in-flow order: every block starts below the previous one (no overlap at any font). */
internal fun reloginSheetChecks(compose: androidx.compose.ui.test.junit4.AndroidComposeTestRule<*, *>, shot: String) {
    compose.waitUntil(30_000) { compose.onAllNodesWithTag("reloginSheet").fetchSemanticsNodes().isNotEmpty() }
    compose.waitUntil(10_000) { compose.onAllNodesWithText("The server needs your password again").fetchSemanticsNodes().isNotEmpty() }
    compose.onNodeWithText("SIGN IN AGAIN").assertExists()
    compose.onNodeWithText("The sign-in for synthetic on 127.0.0.1 no longer works. Maybe the password was changed on the server.").assertExists()
    compose.onNodeWithText("synthetic · 127.0.0.1").assertExists()
    compose.onNodeWithText("Not now · keep browsing").assertExists()
    compose.waitForIdle()
    Thread.sleep(1_000) // sheet slide-in and keyboard
    lg1Shot(shot)
    val order = listOf("reloginKicker", "reloginTitle", "reloginBody", "reloginAccount", "reloginPasswordBlock", "reloginSignIn", "reloginNotNow")
    // Layout positions, not the visible (clipped) bounds: at large fonts the lower blocks sit below the scroll fold.
    val spans = order.map { tag ->
        compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().let { it.positionInRoot.y to it.positionInRoot.y + it.size.height }
    }
    spans.zipWithNext().forEachIndexed { i, (above, below) ->
        assertTrue("${order[i + 1]} starts below ${order[i]} (${below.first} >= ${above.second} px)", below.first >= above.second - 1f)
    }
}

/**
 * LG-1 evidence: a full-screen capture to `/sdcard/qa-tmp-lg1/<name>` (the shell user writes it, so it survives the
 * uninstall; the run pulls and removes the folder). Synthetic data only.
 */
internal fun lg1Shot(name: String) {
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    shell("mkdir -p /sdcard/qa-tmp-lg1")
    Thread.sleep(400) // let ripples and cross-fades settle
    shell("screencap -p /sdcard/qa-tmp-lg1/$name")
}
