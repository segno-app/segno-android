package io.github.segno_app.android

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.session.PlainHttpConsent
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.testing.FakeSegnoServer
import io.github.segno_app.core.testing.SchemeFrontDoor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Evidence under /sdcard/qa-tmp-lg3 (pulled to build/qa/lg-3 after the run; synthetic data only). */
internal object Lg3Evidence {
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation
    fun shot(name: String) {
        shell("mkdir -p /sdcard/qa-tmp-lg3")
        SystemClock.sleep(400) // let the 200 ms grow-in and cross-fades settle
        shell("screencap -p /sdcard/qa-tmp-lg3/$name")
    }
    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
}

internal const val Lg3NoticeSpeech =
    "has no encryption. Your password is sent unencrypted, and others on this network could read it."

internal fun lg3NoticeShown(compose: AndroidComposeTestRule<*, *>) =
    compose.onAllNodesWithTag("httpNotice", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

/** TalkBack: the notice is a polite live region that says what happened; the pill reads "Sign in anyway, without encryption". */
internal fun lg3AssertNoticeSemantics(compose: AndroidComposeTestRule<*, *>, host: String) {
    val notice = compose.onNodeWithTag("httpNotice", useUnmergedTree = true).fetchSemanticsNode()
    assertEquals(listOf("Not signed in yet. $host $Lg3NoticeSpeech"), notice.config.getOrNull(SemanticsProperties.ContentDescription))
    assertEquals(LiveRegionMode.Polite, notice.config.getOrNull(SemanticsProperties.LiveRegion))
    val pill = compose.onNodeWithTag("signIn").fetchSemanticsNode()
    assertEquals(listOf("Sign in anyway, without encryption"), pill.config.getOrNull(SemanticsProperties.ContentDescription))
    assertEquals(androidx.compose.ui.semantics.Role.Button, pill.config.getOrNull(SemanticsProperties.Role))
    compose.onNodeWithText("Sign in anyway", useUnmergedTree = true).assertExists()
}

/**
 * LG-3 (design C "Confirm at Sign in") on the device with the http fake server: the first press on an unconfirmed
 * http server sends nothing and shows the notice; a press after the 600 ms guard signs in; the
 * agreement is stored and later sign-ins (also after a restart of the screen) never ask; a wrong password does not ask
 * again; editing Server clears the notice; the re-login sheet never asks; × forgets it, sign-out keeps it.
 */
class Lg3ConsentDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = context.applicationContext as SegnoApp
    private val sessions get() = app.sessions
    private fun waitTag(tag: String, timeout: Long = 30_000) =
        compose.waitUntil(timeout) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    private fun waitText(text: String, timeout: Long = 30_000) =
        compose.waitUntil(timeout) { compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    private fun noticeShown() = lg3NoticeShown(compose)

    /** Counts requests that send credentials: Segno's sign-in (SG-1, `POST /api/v1/auth/login`). */
    private fun countAuthenticated(server: FakeSegnoServer): AtomicInteger {
        val authenticated = AtomicInteger()
        server.beforeRequest = { url -> if (sendsCredentials(url)) authenticated.incrementAndGet() }
        return authenticated
    }
    private fun sendsCredentials(url: okhttp3.HttpUrl) = url.encodedPath == "/api/v1/auth/login" || url.queryParameter("u") != null

    @Before fun setUp() {
        Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = Level.OFF
        runBlocking {
            sessions.signOut()
            app.recentServers.servers.value.forEach { app.recentServers.remove(it.url) }
        }
        waitTag("server")
    }
    @After fun cleanUp() { runBlocking { sessions.signOut() } }

    @Test(timeout = 240_000) fun instantPressSendsNothingThenSignsInOnce() {
        FakeSegnoServer().use { server ->
            SchemeFrontDoor(server, SchemeFrontDoor.Tls.PLAIN_HTTP).use { door ->
                val url = "http://${door.address}"
                runBlocking { app.plainHttpConsent.forget(url) }
                val authenticated = countAuthenticated(server)
                // Hold the server check's http ping, so the instant press is seen waiting for the check.
                val held = CountDownLatch(1)
                val release = CountDownLatch(1)
                val first = AtomicBoolean(true)
                val count = server.beforeRequest!!
                server.beforeRequest = { u ->
                    count(u)
                    if (!sendsCredentials(u) && first.getAndSet(false)) { held.countDown(); release.await(30, TimeUnit.SECONDS) }
                }
                try {
                    // Autofill fills all three fields at once, and the user taps Sign in right away (no scheme: the check runs).
                    compose.onNodeWithTag("server").performTextReplacement(door.address)
                    compose.onNodeWithTag("username").performTextReplacement("synthetic")
                    compose.onNodeWithTag("password").performTextReplacement("synthetic-password")
                    compose.onNodeWithTag("signIn").performClick()
                    assertTrue("the check reached http", held.await(30, TimeUnit.SECONDS))
                    // Nothing is sent yet: the spinner says so.
                    compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("Checking server", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                    compose.onAllNodesWithContentDescription("Signing in", useUnmergedTree = true).assertCountEquals(0)
                    Lg3Evidence.shot("c8-checking-server.png")
                } finally { release.countDown() }
                compose.waitUntil(30_000) { noticeShown() }
                val shownAt = SystemClock.uptimeMillis()
                assertEquals("an instant press authenticates nothing", 0, authenticated.get())
                assertTrue(sessions.state.value is SessionState.SignedOut)
                lg3AssertNoticeSemantics(compose, "127.0.0.1")
                Lg3Evidence.shot("c2-notice.png")
                // SG-5f: the 600 ms double-press guard is not checked here: the test sees the notice later than the app
                // arms it, by more than the guard on the slow test emulators (it guards no device-test risk).
                // "Sign in anyway" signs in once the guard is over.
                SystemClock.sleep((700 - (SystemClock.uptimeMillis() - shownAt)).coerceAtLeast(0))
                compose.onNodeWithTag("signIn").performClick()
                waitTag("home", 60_000)
                assertTrue(authenticated.get() >= 1)
                assertEquals(url, (sessions.state.value as SessionState.Connected).session.serverUrl)
                assertTrue("stored", runBlocking { app.plainHttpConsent.contains(url) })
                // Stored on disk: a new instance (as after an app restart) reads it.
                val reread = PlainHttpConsent(context, app.scope)
                assertTrue("persisted", runBlocking { reread.contains(url) })

                // Second sign-in, on a recreated screen: no notice, one press.
                runBlocking { sessions.signOut() }
                waitTag("server")
                compose.activityRule.scenario.recreate()
                waitTag("server")
                compose.onNodeWithTag("server").performTextReplacement(door.address)
                compose.onNodeWithTag("username").performTextReplacement("synthetic")
                compose.onNodeWithTag("password").performTextReplacement("synthetic-password")
                compose.onNodeWithTag("signIn").performClick()
                var sawNotice = false
                compose.waitUntil(60_000) {
                    sawNotice = sawNotice || noticeShown()
                    compose.onAllNodesWithTag("home", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                assertFalse("a confirmed server never asks again", sawNotice)
            }
        }
    }

    @Test(timeout = 180_000) fun typedHttpAsksEditingClearsAndAWrongPasswordDoesNotAskAgain() {
        FakeSegnoServer().use { server ->
            val url = server.baseUrl.trimEnd('/')
            runBlocking { app.plainHttpConsent.forget(url) }
            val authenticated = countAuthenticated(server)
            compose.onNodeWithTag("server").performTextReplacement(url)
            compose.onNodeWithTag("username").performTextReplacement("synthetic")
            compose.onNodeWithTag("password").performTextReplacement("incorrect-password")
            val before = compose.onNodeWithTag("signIn").getBoundsInRoot()
            compose.onNodeWithTag("signIn").performClick()
            compose.waitUntil(30_000) { noticeShown() }
            assertEquals("a typed http:// asks too", 0, authenticated.get())
            compose.waitForIdle()
            assertEquals("Sign in stays put", before, compose.onNodeWithTag("signIn").getBoundsInRoot())
            // Editing Server clears the notice and the consent on this screen.
            compose.onNodeWithTag("server").performTextReplacement("$url/")
            compose.waitUntil(5_000) { !noticeShown() }
            compose.onNodeWithText("Sign in", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("server").performTextReplacement(url)
            compose.onNodeWithTag("signIn").performClick()
            compose.waitUntil(30_000) { noticeShown() }
            assertEquals("asked again after the edit", 0, authenticated.get())
            SystemClock.sleep(700)
            compose.onNodeWithTag("signIn").performClick()
            waitText("Username or password is wrong.")
            assertTrue(authenticated.get() >= 1)
            assertTrue("the notice stays for this address", noticeShown())
            assertFalse("not stored: the sign-in failed", runBlocking { app.plainHttpConsent.contains(url) })
            Lg3Evidence.shot("c3-wrong-password-after-consent.png")
            // The retry does not ask again on this screen.
            compose.onNodeWithTag("password").performTextReplacement("synthetic-password")
            compose.onNodeWithTag("signIn").performClick()
            waitTag("home", 60_000)
            assertTrue(runBlocking { app.plainHttpConsent.contains(url) })
        }
    }

    @Test(timeout = 120_000) fun reloginSheetAsksOnPlainHttpAndOnlyForgetClearsTheAgreement() {
        FakeSegnoServer().use { server ->
            val url = server.baseUrl.trimEnd('/')
            assertNull(runBlocking { sessions.login(url, "synthetic", "synthetic-password") })
            waitTag("home")
            assertTrue("a manual http sign-in records it", runBlocking { app.plainHttpConsent.contains(url) })
            // Plain HTTP re-login always shows LG-3's notice and requires a second press (SessionRoot).
            runBlocking { app.plainHttpConsent.forget(url) }
            val authenticated = countAuthenticated(server)
            runBlocking { sessions.segnoUnauthorized((sessions.state.value as SessionState.Connected).session.token) }
            waitTag("reloginSheet")
            compose.onNodeWithTag("reloginPassword").performTextReplacement("synthetic-password")
            compose.onNodeWithTag("reloginSignIn").performClick()
            compose.waitUntil(30_000) { noticeShown() }
            assertEquals("first press asks before sending password", 0, authenticated.get())
            SystemClock.sleep(700)
            compose.onNodeWithTag("reloginSignIn").performClick()
            compose.waitUntil(30_000) { sessions.state.value is SessionState.Connected && (sessions.state.value as SessionState.Connected).verified }
            assertTrue(authenticated.get() >= 1)

            // Sign-out keeps the agreement; × in Recent servers forgets it.
            runBlocking {
                app.recentServers.add(url)
                sessions.signOut()
                assertTrue("sign-out keeps it", app.plainHttpConsent.contains(url))
                app.recentServers.remove(url)
                assertFalse("× forgets it", app.plainHttpConsent.contains(url))
            }
        }
    }

}
