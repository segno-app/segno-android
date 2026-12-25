package io.github.segno_app.android

import android.app.Activity
import android.os.SystemClock
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.core.testing.FakeSegnoServer
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * LG-2 sign-in keyboard motion on a test emulator (no settings changed). All data is synthetic (fake server on 127.0.0.1, `*.example.org`).
 */
class Lg2KeyboardDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SegnoApp
    private lateinit var probe: Lg2Probe

    @Before fun setUp() {
        Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = Level.OFF
        runBlocking {
            app.sessions.signOut()
            app.recentServers.servers.value.forEach { app.recentServers.remove(it.url) }
        }
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("server").fetchSemanticsNodes().isNotEmpty() }
        probe = Lg2Probe(currentActivity(compose)).also { it.install() }
        lg2CloseKeyboard(compose, probe)
        lg2WarmUp(compose, probe)
    }

    @After fun cleanUp() {
        runCatching { probe.uninstall() }
        runBlocking {
            app.recentServers.servers.value.forEach { app.recentServers.remove(it.url) }
            app.sessions.signOut()
        }
    }

    @Test(timeout = 180_000) fun keyboardOpenAndCloseIsOneMotionWithTheInsets() {
        val rest = probe.snapshot()
        val opened = lg2Open(compose, probe, "password")
        lg2AssertOpenMotion(probe, rest, opened)
        Lg2Evidence.shot("open-password.png")

        // A tap on the background (the lockup) closes the keyboard: focus is cleared and the motion plays in reverse.
        probe.start()
        lg2Tap(compose, "loginLogo")
        compose.waitUntil(10_000) { !probe.imeVisible() }
        probe.awaitSettled()
        val closing = probe.stop()
        val end = probe.snapshot()
        lg2AssertMonotonic(closing.mapNotNull { it.signIn?.top }, increasing = true, what = "Sign in while the keyboard closes")
        assertNull("closing the keyboard clears focus", end.focused)
        assertEquals("back to exactly the rest frame (Sign in)", rest.signIn!!.top, end.signIn!!.top, 1.5f)
        assertEquals("back to exactly the rest frame (logo)", rest.logo!!.height, end.logo!!.height, 1.5f)
        assertEquals(rest.logo!!.top, end.logo!!.top, 1.5f)
        Lg2Evidence.shot("closed-rest.png")

        // Closing like back / a swipe (the IME is hidden by the system) clears focus too.
        lg2Open(compose, probe, "password")
        lg2CloseKeyboard(compose, probe)
        compose.waitUntil(5_000) { probe.snapshot().focused == null }
    }

    @Test(timeout = 180_000) fun focusChangeWithTheKeyboardOpenOnlyMovesTheRing() {
        lg2Open(compose, probe, "username")
        val before = probe.snapshot()
        val imeBefore = probe.imeTarget()
        probe.start()
        lg2Tap(compose, "password")
        compose.waitUntil(5_000) { probe.snapshot().focused == "password" }
        SystemClock.sleep(300)
        probe.awaitSettled()
        val frames = probe.stop()
        val after = probe.snapshot()
        assertEquals("password", after.focused)
        assertEquals("the lockup stays (logo top)", before.logo!!.top, after.logo!!.top, 1.5f)
        assertEquals("the lockup stays (logo size)", before.logo!!.height, after.logo!!.height, 1.5f)
        if (probe.imeTarget() == imeBefore) {
            // Same keyboard height: nothing but the ring moves.
            frames.mapNotNull { it.signIn?.top }.forEach { assertEquals("Sign in does not move on a focus change", before.signIn!!.top, it, 1.5f) }
        } else {
            lg2AssertSignInAboveKeyboard(probe, after) // the keyboard changed height: the form follows its edge
        }
        Lg2Evidence.shot("focus-username-to-password.png")
    }

    @Test(timeout = 180_000) fun wrongPasswordKeepsTheKeyboardAndSelectsThePassword() {
        FakeSegnoServer().use { server ->
            agreePlainHttp(server.baseUrl) // LG-3: not about the notice
            compose.onNodeWithTag("server").performTextReplacement(server.baseUrl)
            compose.onNodeWithTag("username").performTextReplacement("synthetic")
            compose.onNodeWithTag("password").performTextReplacement("incorrect-password")
            lg2Open(compose, probe, "password")
            val hidden = mutableListOf<Long>()
            // Hold the sign-in request: Sign in shows its progress state while the fields stay focused and locked.
            val held = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val first = java.util.concurrent.atomic.AtomicBoolean(true)
            server.beforeRequest = { url ->
                // Segno's sign-in request only (SG-1: `POST /api/v1/auth/login`), not the anonymous server check.
                val signIn = url.encodedPath == "/api/v1/auth/login"
                if (signIn && first.getAndSet(false)) { held.countDown(); release.await(30, java.util.concurrent.TimeUnit.SECONDS) }
            }
            val t0 = SystemClock.uptimeMillis()
            try {
            compose.onNodeWithTag("signIn").performClick()
            assertTrue("the sign-in request reached the server", held.await(20, java.util.concurrent.TimeUnit.SECONDS))
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("signInProgress", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            // Accessibility: Sign in announces its progress politely; the locked fields read as unavailable, not editable.
            val progress = compose.onNodeWithContentDescription("Signing in", useUnmergedTree = true).fetchSemanticsNode()
            assertEquals(androidx.compose.ui.semantics.LiveRegionMode.Polite, progress.config.getOrNull(SemanticsProperties.LiveRegion))
            for (tag in listOf("server", "username", "password")) {
                val field = compose.onNodeWithTag(tag).fetchSemanticsNode().config
                assertTrue("$tag reads as unavailable while signing in", field.contains(SemanticsProperties.Disabled))
                assertEquals("Unavailable while signing in", field.getOrNull(SemanticsProperties.StateDescription))
            }
            assertEquals("Password keeps focus while signing in", "password", probe.snapshot().focused)
            assertTrue("the keyboard stays up while signing in", probe.imeVisible())
            Lg2Evidence.shot("signing-in-keyboard-kept.png")
            } finally {
                release.countDown()
                server.beforeRequest = null
            }
            while (compose.onAllNodesWithText("Username or password is wrong.").fetchSemanticsNodes().isEmpty()) {
                if (!probe.imeVisible()) hidden += SystemClock.uptimeMillis() - t0
                check(SystemClock.uptimeMillis() - t0 < 30_000) { "no error after 30 s" }
                SystemClock.sleep(30)
            }
            SystemClock.sleep(600) // the error grows in (200 ms) and focus/selection land
            probe.awaitSettled()
            assertTrue("the keyboard stays up while signing in (hidden at $hidden ms)", hidden.isEmpty() && probe.imeVisible())
            val node = compose.onNodeWithTag("password").fetchSemanticsNode()
            assertFalse("unlocked again after the answer", node.config.contains(SemanticsProperties.Disabled))
            assertEquals(true, node.config.getOrNull(SemanticsProperties.Focused))
            assertEquals("the password is selected", TextRange(0, "incorrect-password".length), node.config.getOrNull(SemanticsProperties.TextSelectionRange))
            lg2AssertSignInAboveKeyboard(probe, probe.snapshot())
            Lg2Evidence.shot("wrong-password-keyboard-kept.png")
        }
    }

    /**
     * The window losing focus (here: the app sent to the background with Home; in use also a password manager's sheet or
     * split screen) hides the keyboard but never clears the field: back in the app, Password is still focused.
     */
    @Test(timeout = 180_000) fun losingWindowFocusKeepsTheFieldFocused() {
        lg2Open(compose, probe, "password")
        val activity = currentActivity(compose)
        fun windowFocused(): Boolean { var f = false; InstrumentationRegistry.getInstrumentation().runOnMainSync { f = activity.hasWindowFocus() }; return f }
        Lg2Evidence.shell("input keyevent KEYCODE_HOME")
        compose.waitUntil(10_000) { !windowFocused() }
        SystemClock.sleep(1_500) // well past the 300 ms a real hide needs to clear focus
        // Back like the launcher does (the existing task comes to the front, same activity).
        val pkg = activity.packageName
        Lg2Evidence.shell("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f 0x10200000 -n $pkg/io.github.segno_app.android.MainActivity")
        compose.waitUntil(10_000) { windowFocused() }
        SystemClock.sleep(800)
        assertEquals("the field keeps focus when the window loses it", "password", probe.snapshot().focused)
        Lg2Evidence.shot("back-from-background.png")
    }

    @Test(timeout = 180_000) fun recentServersOpenOnlyAfterTheKeyboardSettles() {
        runBlocking { app.recentServers.add("https://music.example.org") }
        compose.waitUntil(10_000) {
            compose.onNodeWithTag("server").fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text == "music.example.org"
        }
        val seen = mutableListOf<Pair<Boolean, Boolean>>() // (menu shown, keyboard animating)
        lg2Tap(compose, "server")
        lg2KeyboardOrDismissStylusSheet(compose, probe, "server")
        val t0 = SystemClock.uptimeMillis()
        var shownAt: Lg2Frame? = null
        var shownAtMs = 0L
        // TS-6: the menu's 150 ms wait (a delay in LoginScreen's produceState) runs on the compose rule's virtual main
        // clock. A sync only moves that clock while frames are pending, so once the keyboard has settled and the page is
        // idle it stands still and the menu never opened (the clock moved 208 ms in 10 s of polling). Drive it with the
        // wall clock, as a phone's frames would, so the app's delay elapses in real time.
        val v0 = compose.mainClock.currentTime
        var clockAt = t0
        var maxStep = 0L
        while (SystemClock.uptimeMillis() - t0 < 10_000) {
            val now = SystemClock.uptimeMillis()
            if (now > clockAt) { compose.mainClock.advanceTimeBy(now - clockAt, ignoreFrameDuration = true); maxStep = maxOf(maxStep, now - clockAt); clockAt = now }
            val shown = compose.onAllNodesWithTag("recentServers").fetchSemanticsNodes().isNotEmpty()
            seen += shown to probe.animating
            if (shown) { shownAt = probe.snapshot(); shownAtMs = SystemClock.uptimeMillis(); break }
            SystemClock.sleep(8)
        }
        assertNotNull("the recent-servers menu opened (clock +${compose.mainClock.currentTime - v0} ms over ${SystemClock.uptimeMillis() - t0} ms, " +
            "keyboard end ${probe.lastEndMs - t0} ms)", shownAt)
        assertFalse("never while the keyboard moves: $seen", seen.any { it.first && it.second })
        assertTrue("the keyboard was up when it opened", probe.imeVisible() && probe.imeTarget() > 0)
        // The motion table: the menu fades in 150 ms after the keyboard settles (measured from the IME animation's end).
        val afterSettle = shownAtMs - probe.lastEndMs
        android.util.Log.i("Lg2Recents", "after settle $afterSettle ms, clock steps up to $maxStep ms")
        assertTrue("recents open about 150 ms after the keyboard settled (was $afterSettle ms; clock steps up to $maxStep ms)", afterSettle >= 130)
        // TS-7: let the menu's enter transition run to its end (the rule's clock auto-advances while frames are pending),
        // so the evidence never catches it mid-fade.
        compose.waitForIdle()
        Lg2Evidence.shot("recent-servers-after-settle.png")
    }
}

internal fun currentActivity(compose: AndroidComposeTestRule<*, *>): Activity = compose.activity

/**
 * A finger tap through `input tap` (window = screen coordinates, edge-to-edge). Compose's injected clicks reach Gboard
 * as stylus input and open its "Try out your stylus" sheet instead of the keyboard.
 */
internal fun lg2Tap(compose: AndroidComposeTestRule<*, *>, tag: String) {
    val b = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
    Lg2Evidence.shell("input tap ${b.center.x.toInt()} ${b.center.y.toInt()}")
}

/**
 * Whether [tag]'s focus ring (2 dp accentText #77C3CB) is drawn: samples the window at the middle of the field's left
 * border. An unfocused field's border is white at 6 % over the dark page.
 */
internal fun lg2RingShown(compose: AndroidComposeTestRule<*, *>, tag: String): Boolean = lg2RingSample(compose, tag).shown

/** The sampled pixel of [lg2RingShown], for failure messages. */
internal class Lg2RingSample(val shown: Boolean, val x: Int, val y: Int, val color: Int) {
    override fun toString() = "pixel #%06X at %d,%d".format(color and 0xFFFFFF, x, y)
}

internal fun lg2RingColor(c: Int): Boolean {
    val r = android.graphics.Color.red(c); val g = android.graphics.Color.green(c); val b = android.graphics.Color.blue(c)
    return g > 150 && b > 150 && r < g - 40
}

/**
 * TS-5: samples through the compose rule's capture. Under the rule, the app's animations (the ring's 150 ms tween, and
 * the focus interaction that starts it) run on the rule's main clock, which only advances while the test syncs with
 * Compose. A UiAutomation screenshot taken right after such a sync shows the frame from before the ring was drawn.
 * captureToImage waits for idle (the clock runs the tween to its end), forces a redraw, waits for that frame's commit
 * and copies this window's own surface, so the sample is the ring's settled state.
 */
internal fun lg2RingSample(compose: AndroidComposeTestRule<*, *>, tag: String): Lg2RingSample {
    val b = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
    // The whole window (the field may reach under a bar or the fold at 200 %); edge-to-edge, so root = window = screen.
    val shot = compose.onNode(isRoot() and hasAnyDescendant(hasTestTag(tag))).captureToImage().asAndroidBitmap()
    val dp = compose.density.density
    val x = (b.left + dp).toInt().coerceIn(0, shot.width - 1); val y = b.center.y.toInt().coerceIn(0, shot.height - 1)
    val c = shot.getPixel(x, y)
    shot.recycle()
    return Lg2RingSample(lg2RingColor(c), x, y, c)
}

/** Taps [tag] and records every frame until the keyboard has settled. */
internal fun lg2Open(compose: AndroidComposeTestRule<*, *>, probe: Lg2Probe, tag: String): List<Lg2Frame> {
    probe.progressEvents.clear()
    probe.start()
    lg2Tap(compose, tag)
    // A tap can land while the previous keyboard is still leaving; tap once more if focus did not arrive.
    if (runCatching { compose.waitUntil(2_000) { probe.snapshot().focused == tag } }.isFailure) lg2Tap(compose, tag)
    lg2KeyboardOrDismissStylusSheet(compose, probe, tag)
    try {
        compose.waitUntil(10_000) { probe.imeVisible() && probe.imeTarget() > 0 }
    } catch (e: Throwable) {
        Lg2Evidence.shot("fail-open-$tag.png")
        throw AssertionError("tapping $tag did not open the keyboard (focused: ${probe.snapshot().focused}, ime ${probe.imeTarget()})", e)
    }
    SystemClock.sleep(100)
    probe.awaitSettled()
    val frames = probe.stop()
    assertEquals("the tapped field holds focus", tag, probe.snapshot().focused)
    // TS-5: one sample through the compose rule's capture (see lg2RingSample). The ring's tween runs on the rule's clock,
    // so it had not been drawn yet whenever no Compose sync came after the focus change (every TS-5 diagnostic run, also
    // at animator scale 0); TS-3's screenshot sample raced the frame that the sample's own sync started.
    val scale = android.provider.Settings.Global.getFloat(InstrumentationRegistry.getInstrumentation().targetContext.contentResolver,
        android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    val ring = lg2RingSample(compose, tag)
    var other = ""
    if (!ring.shown) {
        Lg2Evidence.shot("fail-ring-$tag.png")
        // The same pixel through screencap (another capture path), for the report.
        val bytes = Lg2Evidence.shell("screencap -p")
        val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        other = when {
            bmp == null -> "screencap: none"
            ring.x !in 0 until bmp.width || ring.y !in 0 until bmp.height -> "screencap: no sample point (${ring.x}, ${ring.y})"
            else -> "screencap #%06X; capture again %s".format(bmp.getPixel(ring.x, ring.y) and 0xFFFFFF, lg2RingSample(compose, tag))
        }
        bmp?.recycle()
    }
    assertTrue("$tag shows its focus ring ($ring, scale $scale; $other; " +
        "bounds ${compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot}, top inset ${probe.topInset()}, ime ${probe.imeTarget()}, " +
        "focused ${probe.snapshot().focused})", ring.shown)
    return frames
}

/** If Gboard shows its stylus sheet or toolbar instead of the keyboard (test emulators), restore the keyboard and tap again (at most twice). */
internal fun lg2KeyboardOrDismissStylusSheet(compose: AndroidComposeTestRule<*, *>, probe: Lg2Probe, tag: String) {
    // Gboard on the test emulator re-enters its stylus mode on each new Text/URI field; restoring its keyboard shows it
    // for the focused field (that open is not a clean motion sample; the motion checks measure Password opens).
    val end = SystemClock.uptimeMillis() + 20_000
    var restored = 0
    var stylusOff = false
    while (SystemClock.uptimeMillis() < end) {
        if (probe.imeVisible() && probe.imeTarget() > 0) return
        if (!stylusOff && Lg2Gboard.turnOffStylusWriting()) {
            stylusOff = true
            // Back in the app: a fresh focus for the field.
            val activity = currentActivity(compose)
            InstrumentationRegistry.getInstrumentation().runOnMainSync { activity.currentFocus?.clearFocus() }
            SystemClock.sleep(800)
            lg2Tap(compose, tag)
            continue
        }
        if (restored < 3 && Lg2Gboard.dismissStylusOnboarding()) {
            restored++
            SystemClock.sleep(1_000)
            if (probe.snapshot().focused != tag) lg2Tap(compose, tag)
        } else SystemClock.sleep(300)
    }
}

/** The first keyboard show after an install can jump (its window is not ready yet); open and close it once first. */
internal fun lg2WarmUp(compose: AndroidComposeTestRule<*, *>, probe: Lg2Probe) {
    for (tag in listOf("password", "username")) { // Username also meets Gboard's stylus sheet here, if it shows
        lg2Tap(compose, tag)
        lg2KeyboardOrDismissStylusSheet(compose, probe, tag)
        try {
            compose.waitUntil(10_000) { probe.imeVisible() && probe.imeTarget() > 0 }
        } catch (e: Throwable) {
            Lg2Evidence.shot("fail-warmup-$tag.png")
            // ST-1: an exposed hardware keyboard (AVD hw.keyboard=yes with the lid open) makes Gboard show only its "More keyboard
            // options" strip: an emulator set-up problem, not an app one, so the message names it.
            val config = InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration
            val hard = if (config.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS &&
                config.hardKeyboardHidden == android.content.res.Configuration.HARDKEYBOARDHIDDEN_NO) "; a hardware keyboard is exposed on this emulator (AVD hw.keyboard), so Gboard shows no on-screen keyboard" else ""
            throw AssertionError("warm-up: no keyboard for $tag (Gboard restored ${Lg2Gboard.restoredCount}x; stylus page: ${Lg2Gboard.stylusPage}); windows: ${Lg2Gboard.describe()}$hard", e)
        }
        probe.awaitSettled()
        lg2CloseKeyboard(compose, probe)
        // Closing the keyboard clears focus (the page is back at rest, no ring left on a field).
        compose.waitUntil(5_000) { probe.snapshot().focused == null }
        SystemClock.sleep(300)
        for (field in listOf("server", "username", "password")) assertFalse("no ring left on $field", lg2RingShown(compose, field))
    }
}

internal fun lg2CloseKeyboard(compose: AndroidComposeTestRule<*, *>, probe: Lg2Probe) {
    // Like a user: back, handled by the IME (only while it is up, so back never navigates). A programmatic
    // WindowInsetsController.hide() left the app's requested IME visibility "hidden", and the next show on the test
    // emulator then flickered (shown, hidden for a frame or ~90 ms, shown) or did not happen.
    if (probe.imeVisible()) Lg2Evidence.shell("input keyevent KEYCODE_BACK")
    compose.waitUntil(10_000) { !probe.imeVisible() }
    probe.awaitSettled()
    compose.waitForIdle()
}

internal fun lg2AssertMonotonic(values: List<Float>, increasing: Boolean, what: String) {
    assertTrue("$what: no frames", values.size >= 2)
    values.zipWithNext().forEachIndexed { i, (a, b) ->
        val back = if (increasing) a - b else b - a
        assertTrue("$what moves back by $back px at frame $i (a second scroll or a jump): $values", back <= 1f)
    }
}

/** Sign in ends 16 dp ± 2 above the keyboard. */
internal fun lg2AssertSignInAboveKeyboard(probe: Lg2Probe, f: Lg2Frame) {
    val kbTop = probe.windowHeight() - probe.imeTarget()
    val gap = (kbTop - f.signIn!!.bottom) / probe.density
    assertEquals("Sign in ends 16 dp above the keyboard (was $gap dp)", 16f, gap, 2f)
}

/**
 * The open motion: the system's IME animation reached the window (several onProgress values), Sign in only moved up,
 * and it rode the keyboard (several positions, ending 16 dp above it) with no scroll after the keyboard settled. When
 * the lockup shows, it is 64 or 48 dp tall with the wordmark on the logo's centre line 12 dp to its right.
 */
internal fun lg2AssertOpenMotion(
    probe: Lg2Probe, rest: Lg2Frame, frames: List<Lg2Frame>, expectFits: Boolean = true, requireSystemAnimation: Boolean = false,
) {
    // The emulator's Gboard sometimes shows without an inset animation; the page then eases itself (250 ms), so Sign in
    // must ride in several positions either way. Where required, the system animation itself must reach the window.
    val distinct = probe.progressEvents.toSet()
    android.util.Log.i("SegnoLg2", "LG-2 open: ${distinct.size} distinct IME progress values $distinct")
    if (requireSystemAnimation) assertTrue("the IME animation callbacks reach the window under adjustResize ($distinct)", distinct.size >= 3)
    // An empty rect is Sign in clipped below the scroll fold (200 % font at rest), not a position.
    val tops = frames.mapNotNull { f -> f.signIn?.takeIf { it.height > 0f }?.top }
    lg2AssertMonotonic(tops, increasing = false, what = "Sign in while the keyboard opens")
    val positions = tops.map { it.toInt() }.toSet()
    // The page follows the system animation; an emulator that drops frames may deliver only two IME values.
    val needed = minOf(3, maxOf(2, probe.progressEvents.toSet().size))
    assertTrue("Sign in rides the keyboard frame by frame (positions $positions; ${frames.size} frames over " +
        "${frames.lastOrNull()?.atMs?.minus(frames.first().atMs)} ms, ime ${frames.map { it.ime }.toSet()}, animating ${frames.count { it.imeAnimating }})",
        positions.size >= needed)
    val lastAnimating = frames.indexOfLast { it.imeAnimating }
    val settledTops = frames.drop(lastAnimating + 1).mapNotNull { f -> f.signIn?.takeIf { it.height > 0f }?.top }
    settledTops.forEach { assertEquals("no scroll after the keyboard settled", settledTops.first(), it, 1f) }
    val end = probe.snapshot()
    if (!expectFits) return
    lg2AssertSignInAboveKeyboard(probe, end)
    val d = probe.density
    val logo = end.logo!!
    val word = end.word!!
    val lockup = logo.height / d
    assertTrue("lockup is 64 or 48 dp (was $lockup)", abs(lockup - 64f) <= 1.5f || abs(lockup - 48f) <= 1.5f)
    assertEquals("logo docks 20 dp from the left", 20f, logo.left / d, 1.5f)
    assertEquals("wordmark on the logo's centre line", logo.center.y / d, word.center.y / d, 2f)
    assertEquals("wordmark 12 dp right of the logo", logo.right / d + 12f, word.left / d, 2f)
    assertTrue("the lockup sits above Server", logo.bottom <= end.signIn!!.top)
    assertTrue("rest logo was larger", rest.logo!!.height > logo.height)
}
