package io.github.segno_app.android

import android.content.Intent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.diag.BatteryIds
import io.github.segno_app.android.diag.BatteryLog
import io.github.segno_app.android.playback.SegnoPlayer
import io.github.segno_app.android.playback.PlaybackConnection
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.testing.FakeSegnoServer
import io.github.segno_app.core.testing.SyntheticLibrary
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * BAT-2: the screen-off policies through the real app, service and fake server (screen off with KEYCODE_SLEEP,
 * no system setting; run it on a test role). Generated WAV tracks (8 kHz mono, silence-free tone) as Segno originals.
 * Four 3 s tracks with the screen off, the phone holding Segno's live queue: one holder `track` write at each track
 * change (Segno counts the online plays from them, §7.9; the phone sends no `POST /plays`); the next-but-one track's
 * cover is not fetched before its time and each cover once; no waveform request (§6.6: `POST /batch/waveforms`
 * only while the UI is on screen).
 */
@UnstableApi
class Bat2ScreenOffDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command).use { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        }
    }
    private fun <T> onMain(read: () -> T): T { var value: T? = null; compose.runOnUiThread { value = read() }; @Suppress("UNCHECKED_CAST") return value as T }
    private fun waitFor(what: String, timeoutMs: Long, check: () -> Boolean) {
        val until = System.nanoTime() + timeoutMs * 1_000_000
        var steps = 0
        while (!onMain(check)) {
            assertTrue("timed out: $what", System.nanoTime() < until && steps++ < 10_000)
            Thread.sleep(50)
        }
    }

    private fun wav(seconds: Int, hz: Int): ByteArray {
        val rate = 8_000; val frames = rate * seconds
        val buffer = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(frames * 2)
        for (i in 0 until frames) buffer.putShort((3_000 * kotlin.math.sin(2 * Math.PI * hz * i / rate)).toInt().toShort())
        return buffer.array()
    }

    private fun entry(id: String, cover: String, ms: Long) = QueueEntry(id, title = id, artist = "Synthetic Artist", album = "BAT-2",
        albumId = "album-1", coverArtId = cover, durationMs = ms, formatName = "WAV")

    @Test(timeout = 10 * 60_000L) fun screenOffSendsPlaysWithTheBoundaryWrites() {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        val short = (1..4).map { "bat2-$it" }
        FakeSegnoServer().use { server ->
            // Segno media and covers for the generated songs (one cover each, cv_bat2-N).
            server.segnoMedia.originalOverrides = short.mapIndexed { i, id -> id to (wav(3, 300 + 50 * i) to "audio/wav") }.toMap()
            server.segnoMedia.coverOverrides = short.indices.associate { i -> "cv_bat2-${i + 1}" to SyntheticLibrary.albums[0].coverBytes() }
            // Segno Connect: the loaded queue is Segno's, so it must know the songs. One album each (not album-1, whose
            // fake row would give every song cv_album-1), so each song's cover is its own cv_bat2-N.
            short.forEachIndexed { i, id -> server.segnoQueues.songs[id] = io.github.segno_app.core.testing.FakeSegnoQueues.Song(id, id, "bat2-${i + 1}", "BAT-2", 3_000) }
            var connection: PlaybackConnection? = null
            var player: MediaController? = null
            try {
                assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", "synthetic-password") })
                compose.waitUntil(30_000) { compose.onAllNodesWithTag("album-album-1").fetchSemanticsNodes().isNotEmpty() }
                compose.runOnIdle { connection = PlaybackConnection(context) }
                player = connection!!.controller.get(15, TimeUnit.SECONDS)
                val p = player!!

                compose.runOnUiThread {
                    p.setMediaItems(short.mapIndexed { i, id -> SegnoPlayer.mediaItem(entry(id, "cv_bat2-${i + 1}", 3_000)) })
                    p.prepare()
                }
                Thread.sleep(1_500)
                shell("input keyevent KEYCODE_SLEEP")
                waitFor("screen off seen", 10_000) { !app.quietPlayback.screenOn.value }
                val fetchesBefore = BatteryLog.counterValues()[BatteryIds.WAVEFORM_FETCHES]
                val waveformRequestsBefore = server.segnoMedia.waveformRequests.size
                compose.runOnUiThread { p.play() }
                waitFor("second track current", 20_000) { p.currentMediaItemIndex == 1 }
                // Quiet keeps the next cover (+1) so lock screen / Auto never lose it at a track change; nothing beyond +1.
                assertFalse("the fourth track's cover (+2) is not fetched while the second plays with the screen off: ${server.segnoMedia.coverRequests}",
                    server.segnoMedia.coverRequests.any { it.startsWith("cv_bat2-4?") })
                waitFor("third track current", 20_000) { p.currentMediaItemIndex == 2 }
                waitFor("current cover available at its track change", 10_000) { server.segnoMedia.coverRequests.any { it.startsWith("cv_bat2-3?") } }
                waitFor("queue played out", 30_000) { !p.isPlaying && p.currentMediaItemIndex == 3 }
                Thread.sleep(2_000)
                // Connect v2 reports track boundaries through live playback and uploads completed plays separately.
                val tracks = server.segnoQueues.requests.filter { it.method == "PATCH" && it.path == "live/playback" }
                    .map { org.json.JSONObject(it.body).optInt("index", -1) }
                val boundaries = (1..3).toList()
                assertEquals("one playback write per boundary, in order: $tracks", boundaries, tracks.filter { it in boundaries }.distinct())
                assertEquals("each boundary written once: $tracks", boundaries.size, tracks.count { it in boundaries })
                waitFor("completed plays uploaded", 10_000) { server.segnoMedia.plays.map { it.songId }.containsAll(short) }
                assertEquals("one play per completed song", short, server.segnoMedia.plays.distinctBy { it.playId }.map { it.songId }.filter { it in short })
                val covers = server.segnoMedia.coverRequests.map { it.substringBefore('?') }.filter { it.startsWith("cv_bat2-") }
                assertEquals("each cover fetched once: ${server.segnoMedia.coverRequests}", covers.distinct(), covers)
                assertEquals("no waveform request with the screen off", fetchesBefore, BatteryLog.counterValues()[BatteryIds.WAVEFORM_FETCHES])
                assertEquals("no POST /batch/waveforms with the screen off", waveformRequestsBefore, server.segnoMedia.waveformRequests.size)
            } finally {
                shell("input keyevent KEYCODE_WAKEUP")
                compose.runOnIdle { player?.clearMediaItems(); connection?.close() }
                context.stopService(Intent(context, PlaybackService::class.java))
                runBlocking { app.sessions.signOut() }
            }
        }
    }

    // BAT-4: requests per track change with the screen off;
    // per track change at most 2 cover requests, each cover once; Segno Connect: one holder `track` write per change.
    private class Track(val id: String, val albumId: String, val track: Int)

    @Test(timeout = 6 * 60_000L) fun screenOffTrackChangesFetchEachCoverOnce() {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        java.io.File(context.cacheDir, "artwork").deleteRecursively()
        val albums = listOf("bat4-a", "bat4-b")
        val shown = listOf("bat4-c", "bat4-d")
        fun songsOf(ids: List<String>) = ids.flatMap { album -> (1..3).map { n -> Track("$album-$n", album, n) } }
        val songs = songsOf(albums)
        val shownSongs = songsOf(shown)
        FakeSegnoServer().use { server ->
            // Segno originals and one cover per album (cv_bat4-x) from the fake's Segno half.
            server.segnoMedia.originalOverrides = (songs + shownSongs).mapIndexed { i, s -> s.id to (wav(3, 300 + 40 * i) to "audio/wav") }.toMap()
            server.segnoMedia.coverOverrides = (albums + shown).associate { "cv_$it" to SyntheticLibrary.albums[0].coverBytes() }
            (songs + shownSongs).forEach { s -> server.segnoQueues.songs[s.id] = io.github.segno_app.core.testing.FakeSegnoQueues.Song(s.id, s.id, s.albumId, s.albumId, 3_000) }
            val queueLog = server.segnoQueues.requests
            val queueWindows = mutableListOf<List<String>>()
            var connection: PlaybackConnection? = null
            var player: MediaController? = null
            try {
                assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", "synthetic-password") })
                compose.waitUntil(30_000) { compose.onAllNodesWithTag("album-album-1").fetchSemanticsNodes().isNotEmpty() }
                compose.runOnIdle { connection = PlaybackConnection(context) }
                player = connection!!.controller.get(15, TimeUnit.SECONDS)
                val p = player!!
                fun queue(songs: List<Track>) = compose.runOnUiThread {
                    p.setMediaItems(songs.map { s -> SegnoPlayer.mediaItem(QueueEntry(s.id, title = s.id, artist = "Synthetic Artist",
                        album = s.albumId, albumId = s.albumId, coverArtId = "cv_${s.albumId}", trackNumber = s.track, durationMs = 3_000, formatName = "WAV")) })
                    p.prepare()
                }
                val covers = server.segnoMedia.coverRequests
                /** Cover requests ("<coverId>?size=<size>") per track change (index 0: from the start of playback to the first change). */
                fun play(songs: List<Track>): List<List<String>> {
                    val start = covers.size
                    compose.runOnUiThread { p.play() }
                    val marks = mutableListOf(start)
                    val queueMarks = mutableListOf(queueLog.size)
                    queueWindows.clear()
                    var index = 0
                    val until = System.nanoTime() + 60_000_000_000L
                    while (true) {
                        assertTrue("timed out playing the queue", System.nanoTime() < until)
                        val (now, playing) = onMain { p.currentMediaItemIndex to p.isPlaying }
                        if (now != index) { index = now; marks += covers.size; queueMarks += queueLog.size }
                        if (index == songs.lastIndex && !playing) break
                        Thread.sleep(50)
                    }
                    Thread.sleep(5_000) // the last completion's album-resume work and any late cover loads
                    val log = covers.toList()
                    marks += log.size
                    val queued = queueLog.toList().map { "${it.method} ${it.path}" }
                    queueWindows += queueMarks.zipWithNext { a, b -> queued.subList(a, b) }
                    return marks.zipWithNext { a, b -> log.subList(a, b) }
                }
                fun describe(windows: List<List<String>>) = windows.mapIndexed { i, w -> "change $i: $w" }.joinToString("; ")

                // Screen on: the UI (Now Playing / mini player, accent, atmosphere) and the session share each new cover.
                queue(shownSongs)
                Thread.sleep(1_500)
                val onWindows = play(shownSongs)

                queue(songs)
                Thread.sleep(1_500)
                shell("input keyevent KEYCODE_SLEEP")
                waitFor("screen off seen", 10_000) { !app.quietPlayback.screenOn.value }
                Thread.sleep(1_000)
                val windows = play(songs)
                val run = windows.flatten()
                val report = describe(windows) + " | screen on: " + describe(onWindows)
                // The per-change requests in the instrumentation output (the report quotes them).
                instrumentation.sendStatus(0, android.os.Bundle().apply { putString("bat4", "screen off: $report") })
                assertEquals("5 track changes: $report", 6, windows.size)
                windows.forEachIndexed { i, w -> assertTrue("cover requests <= 2 at change $i: $report", w.size <= 2) }
                assertEquals("each cover id fetched once: $report", run.map { it.substringBefore('?') }.distinct().size, run.size)
                // Segno Connect: between the start and the end, one queue request per track change (the holder's `track` write).
                queueWindows.drop(1).forEachIndexed { i, w -> assertTrue("queue requests <= 1 at change ${i + 1}: $queueWindows", w.size <= 1) }
                assertTrue("the holder's track writes: $queueWindows", queueWindows.drop(1).flatten().all { it == "PATCH live/playback" })
                val on = onWindows.flatten()
                assertEquals("screen on, each cover request (id, size) once: ${describe(onWindows)}", on.distinct(), on)
            } finally {
                shell("input keyevent KEYCODE_WAKEUP")
                compose.runOnIdle { player?.clearMediaItems(); connection?.close() }
                context.stopService(Intent(context, PlaybackService::class.java))
                runBlocking { app.sessions.signOut() }
            }
        }
    }
}
