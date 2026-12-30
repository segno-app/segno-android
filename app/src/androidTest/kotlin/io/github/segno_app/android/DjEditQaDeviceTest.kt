package io.github.segno_app.android

import android.os.Bundle
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.PlaybackConnection
import io.github.segno_app.android.playback.START_STATION
import io.github.segno_app.android.playback.StationCommands
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * BP-CONN-40 on QA-Segno: this phone plays the Liked DJ, and another device (a sign-in of its own, no player) edits the
 * DJ queue: it removes the coming album and puts a song next. The phone keeps playing the same song and the DJ, and its
 * list follows Segno's. It changes the account's live queue, so it runs with `run_instrumentation.py --qa
 * --qa-file <file>` against a test account of its own (never QA-Segno's shared baseline account).
 */
@UnstableApi
class DjEditQaDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    private var connection: PlaybackConnection? = null
    private var player: MediaController? = null
    private var otherToken: String? = null

    private fun <T> onMain(block: () -> T): T {
        var out: Result<T>? = null
        instrumentation.runOnMainSync { out = runCatching(block) }
        return out!!.getOrThrow()
    }

    private fun waitFor(what: String, timeoutMs: Long = 30_000, check: () -> Boolean) {
        val until = System.nanoTime() + timeoutMs * 1_000_000
        while (!runCatching(check).getOrDefault(false)) {
            assertTrue("timed out: $what", System.nanoTime() < until); Thread.sleep(200)
        }
    }

    private val base get() = SegnoQa.login()!!.url.trimEnd('/')
    private val otherDevice = UUID.randomUUID().toString()

    /** The other device's request: `Segno-Device` names it a non-player script (api-v1 §7.9.17). */
    private fun other(method: String, path: String, body: JSONObject? = null, auth: Boolean = true): Pair<Int, JSONObject?> {
        val c = URL(base + "/api/v1" + path).openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 5_000; c.readTimeout = 15_000
        c.setRequestProperty("Segno-Device", "installId=$otherDevice; name=DJ%20edit%20test; platform=script; app=dj-edit-test; kind=other; player=0")
        if (auth) c.setRequestProperty("Authorization", "Bearer $otherToken")
        if (body != null) {
            c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        return code to text.takeIf { it.startsWith("{") }?.let(::JSONObject)
    }

    private fun live() = app.connect.store.state.value
    private fun items() = onMain { (0 until player!!.mediaItemCount).map { player!!.getMediaItemAt(it).mediaId.removePrefix("song/") } }
    private fun current() = onMain { player!!.currentMediaItem?.mediaId?.removePrefix("song/") }
    private fun station() = onMain { player!!.sessionExtras.getString(StationCommands.EXTRA_STATION) }

    @Test(timeout = 300_000) fun anEditFromAnotherDeviceKeepsTheDjPlaying() {
        org.junit.Assert.assertTrue("Refusing to sign out an app that is not an isolated test build", context.packageName.startsWith("io.github.segno_app.android."))
        instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS").close()
        val session = SegnoQa.signIn(app.sessions)
        SegnoQa.awaitIndex(app, session)
        compose.waitUntil(30_000) { compose.onAllNodesWithTag("home").fetchSemanticsNodes().isNotEmpty() }
        onMain { connection = PlaybackConnection(context) }
        player = connection!!.controller.get(15, TimeUnit.SECONDS)
        waitFor("the live view") { live().connected && live().snapshot != null && app.connect.deviceId != null }

        // This phone starts Liked and plays it.
        val args = Bundle().apply { putString(StationCommands.ARG_STATION, "liked"); putString(StationCommands.ARG_NAME, "Liked") }
        onMain { player!!.sendCustomCommand(SessionCommand(START_STATION, Bundle.EMPTY), args) }
        waitFor("the phone plays Liked", 60_000) {
            live().queue?.station == "liked" && live().activePlayer?.deviceId == app.connect.deviceId && onMain { player!!.isPlaying }
        }
        val playing = current()

        // The other device signs in and edits the DJ queue.
        val login = SegnoQa.login()!!
        val (status, answer) = other("POST", "/auth/login", JSONObject().put("username", login.user).put("password", login.password)
            .put("device", JSONObject().put("id", otherDevice)), auth = false)
        assertEquals("the other device's sign-in", 200, status)
        otherToken = answer!!.getString("token")
        val q = live().queue!!
        val albums = q.albumIds!!
        val playingAlbum = albums[q.currentIndex]
        val coming = albums.indices.filter { it > q.currentIndex && albums[it] != playingAlbum }
        assertTrue("a coming album to remove: $albums", coming.isNotEmpty())
        // Read stable entry IDs from the authoritative live snapshot; indices are not edit identifiers in Connect v2.
        val (liveStatus, liveAnswer) = other("GET", "/live")
        assertEquals("read live queue", 200, liveStatus)
        val liveQueue = liveAnswer!!.getJSONObject("queue")
        assertEquals("the same live queue", q.id, liveQueue.getString("id"))
        val entries = liveQueue.getJSONArray("entries")
        assertEquals("the queue has not changed", q.items, (0 until entries.length()).map { entries.getJSONObject(it).getString("songId") })
        val entryIds = JSONArray(coming.map { entries.getJSONObject(it).getString("entryId") })
        val (removed, removeAnswer) = other("POST", "/live/command", JSONObject().put("action", "edit_remove").put("entryIds", entryIds)
            .put("baseItemsVersion", liveQueue.getLong("itemsVersion")))
        assertEquals("remove the coming album: $removeAnswer", 200, removed)
        val song = q.items!![coming.first()]
        val (next, _) = other("POST", "/live/command", JSONObject().put("action", "edit_insert").put("at", "next").put("songIds", JSONArray(listOf(song))))
        assertEquals("Play Next from the other device", 200, next)

        // The phone keeps the song and the DJ, and shows Segno's list.
        waitFor("the phone's list follows Segno's") {
            val segno = live().queue
            segno?.items != null && items() == segno.items && segno.items!!.size > q.currentIndex + 1 &&
                segno.items!![q.currentIndex + 1] == song
        }
        assertEquals("the same song plays", playing, current())
        assertTrue("still playing", onMain { player!!.isPlaying })
        assertEquals("still the DJ", "liked", station())
        assertEquals("still Liked on Segno", "liked", live().queue?.station)
        val after = live().queue!!.albumIds!!
        assertTrue("the DJ added an album after the playing one: $after", after.last() != playingAlbum)
    }

    @After fun teardown() {
        otherToken?.let { runCatching { other("POST", "/auth/logout") } }
        runCatching { onMain { connection?.close() } }
        player = null; connection = null
    }
}
