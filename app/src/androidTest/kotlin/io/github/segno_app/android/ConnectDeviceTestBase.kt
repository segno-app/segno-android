package io.github.segno_app.android

import android.content.Intent
import android.media.AudioManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.PlaybackConnection
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.connect.LiveDevice
import io.github.segno_app.core.connect.LiveState
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runners.MethodSorters

/**
 * The shared part of the Segno Connect device tests with the Python test device (`tools/segno-connect-client`): sign-in
 * to the local Segno (`run_instrumentation.py --qa --qa-file …`), the bot's control port (`botControl`), the
 * live view and the phone's MediaController. Run by `tools/segno-connect-client/handover.py`.
 */
@UnstableApi
abstract class ConnectDeviceTestBase {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    protected val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    protected val context get() = instrumentation.targetContext
    protected val app get() = context.applicationContext as SegnoApp
    protected var connection: PlaybackConnection? = null
    protected var player: MediaController? = null
    protected val botUrl: String? get() = InstrumentationRegistry.getArguments().getString("botControl")

    // ---- helpers ----

    protected fun <T> onMain(block: () -> T): T {
        var out: Result<T>? = null
        instrumentation.runOnMainSync { out = runCatching(block) }
        return out!!.getOrThrow()
    }

    protected fun waitFor(what: String, timeoutMs: Long = 20_000, check: () -> Boolean) {
        val until = System.nanoTime() + timeoutMs * 1_000_000
        while (!runCatching(check).getOrDefault(false)) { assertTrue("timed out: $what", System.nanoTime() < until); Thread.sleep(200) }
    }

    /** One line to the test device (`segno_connect ctl`): its `result`. */
    protected fun bot(vararg words: String): Any? {
        val c = URL(botUrl!!).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 5_000; c.readTimeout = 30_000
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(JSONObject().put("words", JSONArray(words.toList())).toString().toByteArray()) }
        val text = (if (c.responseCode in 200..299) c.inputStream else c.errorStream).bufferedReader().use { it.readText() }
        val obj = JSONObject(text)
        check(!obj.has("error")) { "bot ${words.joinToString(" ")}: ${obj.getString("error")}" }
        return obj.opt("result")
    }
    protected fun botState(): JSONObject = (bot("status") as JSONObject).getJSONObject("bot")
    protected val botId: String by lazy { (bot("status") as JSONObject).getJSONObject("device").getString("id") }

    protected fun live(): LiveState = app.connect.store.state.value
    protected val me: String get() = app.connect.deviceId!!
    protected fun holder(): String? = live().queue?.lease?.deviceId
    protected fun p() = player!!
    protected val audio get() = context.getSystemService(AudioManager::class.java)
    /** The app's media notification (Media3's id 1001): a viewer has none (no lock-screen player either, spec §3). */
    protected fun mediaNotification() = context.getSystemService(android.app.NotificationManager::class.java)
        .activeNotifications.any { it.id == 1001 }

    protected fun albums(): List<String> {
        val body = (bot("get", "/albums") as JSONObject).getJSONObject("body").getJSONArray("items")
        return (0 until body.length()).map { body.getJSONObject(it).getString("id") }.sorted()
    }

    /** The bot loads [album] and plays it (`target: here`); this phone follows as a viewer. */
    protected fun botPlays(album: String = albums().first()) {
        bot("load", "album", album, "here")
        waitFor("the bot holds and plays") { holder() == botId && live().queue?.state == "playing" && botState().getBoolean("playing") }
    }

    /** This device takes the music ("Play on" → its own row, `DeviceHeader.ownLabel()`): `play_here`. */
    protected fun phonePlays() {
        if (holder() == null) botPlays()
        onMain { app.connect.transfer(LiveDevice(me, io.github.segno_app.core.segno.DeviceHeader.ownLabel(), "android", online = true, canPlay = true)) }
        waitFor("this phone holds and plays") { holder() == me && live().queue?.state == "playing" && audio.isMusicActive }
    }

    /** Segno's end-of-queue setting (api-v1 §7.9.12, web only): the admin login, then `end=<stop|stationId>`. */
    protected fun setEndOfQueue(end: String) {
        val login = SegnoQa.login()!!
        val base = login.url.trimEnd('/')
        fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
        fun post(path: String, form: String, cookie: String?) = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; instanceFollowRedirects = false; connectTimeout = 5_000; readTimeout = 10_000
            setRequestProperty("Origin", base); setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            cookie?.let { setRequestProperty("Cookie", it) }
            outputStream.use { it.write(form.toByteArray()) }
        }
        val signIn = post("/login", "username=${enc(login.user)}&password=${enc(login.password)}", null)
        val cookie = signIn.headerFields["Set-Cookie"]?.firstOrNull()?.substringBefore(';')
        assertTrue("the admin login (${signIn.responseCode})", cookie != null && signIn.responseCode == 303)
        val saved = post("/settings/end-of-queue", "end=${enc(end)}", cookie)
        val location = saved.getHeaderField("Location").orEmpty()
        assertTrue("end of queue = $end saved ($location)", saved.responseCode == 303 && "Saved" in location && "bad=1" !in location)
    }

    /** This phone plays the last song of its (album) queue, [leftMs] before its end. */
    protected fun phoneAtTheLastSong(leftMs: Long) {
        botPlays() // a fresh album queue, never a station queue left live by an earlier test
        phonePlays()
        assertTrue("an album queue", live().queue?.station == null)
        val last = live().queue!!.items!!.size - 1
        onMain { p().seekTo(last, 0) }
        waitFor("the last song plays") { onMain { p().currentMediaItemIndex == last && p().duration > 0 } && audio.isMusicActive }
        onMain { p().seekTo(last, p().duration - leftMs) }
    }

    @Before fun setup() {
        org.junit.Assert.assertTrue("Refusing to sign out an app that is not an isolated test build", context.packageName.startsWith("io.github.segno_app.android."))
        assumeTrue("no test device (run with tools/segno-connect-client/handover.py)", botUrl != null)
        // These tests change Connect state on purpose: only a local test Segno, never QA-Segno.
        // No host in the text (docs/rules/devices.md).
        val host = SegnoQa.login()?.url?.let { runCatching { java.net.URI(it).host }.getOrNull() }
        assertTrue("segno.qa.url must be a loopback test Segno (10.0.2.2, 127.0.0.1, localhost, ::1)", host in LOOPBACK_HOSTS)
        instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS").close()
        val connected = (app.sessions.state.value as? SessionState.Connected)?.session
        if (connected == null) {
            val session = SegnoQa.signIn(app.sessions)
            SegnoQa.awaitIndex(app, session)
        }
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("home").fetchSemanticsNodes().isNotEmpty() }
        onMain { connection = PlaybackConnection(context) }
        player = connection!!.controller.get(15, TimeUnit.SECONDS)
        waitFor("the live view", 30_000) { live().connected && live().snapshot != null && app.connect.deviceId != null }
    }

    @After fun teardown() {
        runCatching { onMain { connection?.close() } }
        player = null; connection = null
        runCatching { bot("release") }
    }

}

/** The hosts a local test Segno is reached at (the emulator's view of this Mac, or the Mac itself). */
internal val LOOPBACK_HOSTS = setOf("10.0.2.2", "127.0.0.1", "localhost", "::1", "[::1]")
