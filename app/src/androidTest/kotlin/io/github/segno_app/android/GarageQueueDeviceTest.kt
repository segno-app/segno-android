package io.github.segno_app.android

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.SegnoPlayer
import io.github.segno_app.android.playback.PlaybackDiagnostics
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.cache.TrackKey
import io.github.segno_app.core.connectivity.Reachability.Link
import io.github.segno_app.core.playback.PlaybackController
import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.sync.LocalQueueStore
import io.github.segno_app.core.testing.FakeSegnoServer
import io.github.segno_app.core.testing.SyntheticLibrary
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The "garage case": weak or no signal, so the app goes offline while a queue of six
 * songs plays, of which only two are on the phone. The queue's song ids and order must stay the same at every step:
 * the offline switch (server unreachable, then the offer taken), playback reaching a song that is not on the phone
 * (natural advance and a user Next), a restart of the playback service while offline, and the server coming back.
 * Back online, Segno Connect decides (ADR-017): a paused phone shows Segno's live queue; one still playing hands its
 * music over (one `load` with its songs and position). Every step reports what it saw as an instrumentation status line (`garage=`), so the run log shows wait vs skip.
 *
 * "Restart" is the playback service destroyed and created again in the same process (a fresh PlaybackController, its
 * queue gone from memory, the local queue keeper re-created), as the other cold-start device tests do; a real
 * process death cannot be driven from inside one instrumentation run. Fake server, synthetic data only.
 */
class GarageQueueDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    private val queueDir get() = java.io.File(context.noBackupFilesDir, "queue")
    private var media3: MediaController? = null
    @Volatile private var core: PlaybackController? = null

    /** g1 and g4 are on the phone; the others stream only (aliases of the synthetic tracks). */
    private val ids = listOf("g1", "g2", "g3", "g4", "g5", "g6")
    private val onPhone = setOf("g1", "g4")
    private val expected = ids.map { "song/$it" }
    private val aliases = mapOf("g1" to "track-1", "g2" to "track-2", "g3" to "track-3", "g4" to "track-1", "g5" to "track-2", "g6" to "track-3",
        "g7" to "track-1")

    private fun <T> main(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
    private fun eventually(what: String, timeoutMs: Long = 20_000, check: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var tries = 0
        while (!check()) {
            if (SystemClock.elapsedRealtime() >= deadline || ++tries >= 4_000) throw AssertionError("Timed out: $what; ${describe()}")
            Thread.sleep(25)
        }
    }
    private fun report(step: String, detail: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("garage", "$step: $detail") })
    }
    private fun controllerIds() = main { media3!!.let { c -> (0 until c.mediaItemCount).map { c.getMediaItemAt(it).mediaId } } }
    private fun coreIds() = main { core?.queue?.map { "song/${it.songId}" }.orEmpty() }
    private fun describe(): String = main {
        val c = core
        "count=${c?.queue?.size} index=${c?.currentIndex} song=${c?.currentEntry?.songId} playing=${c?.isPlaying} " +
            "waiting=${c?.state?.value?.waiting != null} status=${c?.state?.value?.status} link=${app.reachability.state.value.link}"
    }
    /** The queue's ids and order, in the service's controller and on the Media3 session, against the loaded queue. */
    private fun assertQueue(step: String, queue: List<String> = expected) {
        assertEquals("$step (player)", queue, coreIds())
        eventually("$step: session shows the queue") { controllerIds() == queue }
        report(step, "queue identical; ${describe()}")
    }
    /** The account's local queue copy (`OwnQueueFiles`: `queue/<accountKey>.json`). */
    private fun store(): LocalQueueStore =
        LocalQueueStore(java.io.File(queueDir, (app.sessions.state.value as SessionState.Connected).session.accountKey + ".json"))
    private fun connect(): MediaController = main {
        MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
    }.get(20, TimeUnit.SECONDS).also { media3 = it }

    @Before fun setup() {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS").close()
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        queueDir.deleteRecursively()
        PlaybackDiagnostics.controllerCreated = { core = it }
    }

    @After fun teardown() {
        main { media3?.let { it.clearMediaItems(); it.release() }; media3 = null }
        PlaybackDiagnostics.controllerCreated = null
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        queueDir.deleteRecursively()
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    /**
     * Signs in, puts g1 and g4 into the track cache, loads the six songs and plays; the server then goes away (the offer
     * is taken) and playback runs into the songs that are not on the phone. Returns with the service paused, offline.
     */
    private fun playIntoTheGarage(server: FakeSegnoServer) {
        // Segno rows (and track-1 media) for the generated songs, so their planted copies match the index.
        server.segnoMedia.generatedSongs = aliases.keys.mapIndexed { i, id -> io.github.segno_app.core.testing.FakeSegnoMedia.GeneratedSong(id, "album-1", 10 + i) }
        // Streams and downloads of the songs not on the phone hang until the server is gone, so nothing reads them ahead
        // while online (read-ahead fetches through `/download`).
        val serverGone = CountDownLatch(1)
        server.beforeEndpoint = { path ->
            if (path.startsWith("songs/") && (path.endsWith("/stream") || path.endsWith("/download")) && path.split('/')[1] !in onPhone) serverGone.await(60, TimeUnit.SECONDS)
        }
        assertTrue(runBlocking { app.sessions.login(server.baseUrl, "synthetic", "synthetic-password") } == null)
        queueDir.deleteRecursively()
        eventually("track cache") { app.trackCache != null }
        val bytes = SyntheticLibrary.albums.first().tracks.first().bytes("raw")
        for (id in onPhone) plantCopy(app.trackCache!!, TrackKey(id, StreamFormat.RAW), bytes, app.library)
        val controller = connect()
        eventually("playback service") { core != null }
        main {
            controller.setMediaItems(ids.mapIndexed { i, id -> SegnoPlayer.mediaItem(QueueEntry(id, title = "Garage ${i + 1}",
                artist = "Synthetic Artist", album = "Synthetic Green", albumId = "album-1", coverArtId = "cv_album-1", durationMs = 2083)) })
            controller.prepare(); controller.play()
        }
        eventually("g1 plays") { main { core!!.state.value.isActuallyPlaying && core!!.currentEntry?.songId == "g1" } }
        assertQueue("1 loaded, playing g1 (on the phone)")
        eventually("local copy of the queue") { store().read()?.entries?.map { it.songId } == ids }

        // The garage: the server stops answering, the confirming probe makes it unreachable (the offer), the user takes it.
        server.goOffline(); serverGone.countDown()
        app.reachability.failed()
        assertQueue("2a server gone")
        // The offer comes from the housekeeping probe, minutes later: the
        // test stands in for that probe, once a second, to stay inside 30 s. A failure in the first 5 s after playback
        // starts is ignored (OF-2 grace), so one call is not enough.
        val offerBy = SystemClock.elapsedRealtime() + 30_000
        while (app.reachability.state.value.link != Link.UNREACHABLE) {
            if (SystemClock.elapsedRealtime() >= offerBy) throw AssertionError("Timed out: offer shown; ${describe()}")
            Thread.sleep(1_000)
            app.reachability.failed()
        }
        assertQueue("2b unreachable (offer shown)")
        app.reachability.chooseOffline()
        assertEquals(Link.OFFLINE_CHOSEN, app.reachability.state.value.link)
        assertQueue("2c offline mode chosen")

        // Natural advance from g1 into g2 (not on the phone): wait or skip?
        eventually("g1 ended", 30_000) { main { core!!.currentIndex != 0 || core!!.state.value.waiting != null } }
        Thread.sleep(3_000) // a skip would have happened by now
        val natural = main { "index=${core!!.currentIndex} song=${core!!.currentEntry?.songId} waiting=${core!!.state.value.waiting != null} status=${core!!.state.value.status}" }
        report("3 natural advance into g2 (not on phone)", natural)
        assertEquals("natural advance: stays on g2 and waits ($natural)", "g2", main { core!!.currentEntry?.songId })
        assertTrue("natural advance waits for the connection ($natural)", main { core!!.state.value.waiting != null })
        assertQueue("3 waiting at g2")

        // A user Next onto g3 (not on the phone either).
        main { controller.seekToNextMediaItem() }
        eventually("Next to g3") { main { core!!.currentEntry?.songId == "g3" } }
        Thread.sleep(3_000)
        val tapped = main { "index=${core!!.currentIndex} song=${core!!.currentEntry?.songId} waiting=${core!!.state.value.waiting != null} status=${core!!.state.value.status}" }
        report("4 user Next onto g3 (not on phone)", tapped)
        assertEquals("user Next: stays on g3 ($tapped)", "g3", main { core!!.currentEntry?.songId })
        assertTrue("user Next waits for the connection ($tapped)", main { core!!.state.value.waiting != null })
        assertQueue("4 waiting at g3")

        // The user picks g4 (on the phone): it plays, ends, and the advance meets g5 (not on the phone).
        main { controller.seekTo(3, 0); controller.play() }
        eventually("g4 plays from the phone") { main { core!!.currentEntry?.songId == "g4" && core!!.state.value.isActuallyPlaying } }
        assertQueue("5a playing g4 offline")
        eventually("g4 ended", 30_000) { main { core!!.currentIndex == 4 } }
        Thread.sleep(3_000)
        val second = main { "index=${core!!.currentIndex} song=${core!!.currentEntry?.songId} waiting=${core!!.state.value.waiting != null} status=${core!!.state.value.status}" }
        report("5b natural advance into g5 (not on phone)", second)
        assertEquals("second advance: stays on g5 ($second)", "g5", main { core!!.currentEntry?.songId })
        assertQueue("5b waiting at g5")
        main { controller.pause() }
        assertQueue("5c paused at g5")
        eventually("local copy written") { store().read()?.entries?.map { "song/${it.songId}" } == expected }
    }

    /** Destroys the playback service and connects again: a fresh controller (empty) and coordinator, still offline. */
    private fun restartService(): PlaybackController {
        val before = core!!
        main { media3?.release(); media3 = null }
        core = null
        context.stopService(Intent(context, PlaybackService::class.java))
        Thread.sleep(1_500)
        connect()
        eventually("a new playback service") { core != null }
        assertNotSame("the service was really re-created", before, core)
        return core!!
    }


    /**
     * Restart while offline: the local copy is restored at the service start. Back online the phone is paused,
     * so it gives way to Segno's live queue (ADR-017): the queue it loaded at the start, at Segno's place, not g5.
     */
    @Test(timeout = 300_000) fun garageQueueSurvivesOfflineRestartAndServerReturn() {
        FakeSegnoServer().use { server ->
            playIntoTheGarage(server)
            restartService()
            Thread.sleep(3_000)
            val local = store().read()?.entries?.map { "song/${it.songId}" }
            report("6 after restart, offline", "player=${coreIds().size} items; local copy identical=${local == expected}; ${describe()}")
            assertEquals("local copy after restart", expected, local)
            val afterRestart = coreIds()
            assertTrue("after restart the player is empty or holds the same queue: $afterRestart", afterRestart.isEmpty() || afterRestart == expected)

            val phone = (app.sessions.state.value as SessionState.Connected).session.deviceId!!
            val before = server.segnoQueues.requestsOf(phone).size
            server.goOnline()
            eventually("back online", 90_000) { app.reachability.state.value.link == Link.ONLINE }
            val live = server.segnoQueues.allQueues.singleOrNull { it.items == ids }
            assertTrue("Segno has the queue loaded at the start: ${server.segnoQueues.allQueues.map { it.items }}", live != null)
            eventually("the paused phone shows Segno's live queue", 30_000) {
                controllerIds() == expected && main { media3!!.currentMediaItemIndex } == server.segnoQueues.queue(live!!.id)!!.currentIndex
            }
            report("7 back online", "shown index=${main { media3!!.currentMediaItemIndex }}, Segno's index=${server.segnoQueues.queue(live!!.id)!!.currentIndex}; ${describe()}")
            // The phone's own player stays paused. (The session shows Segno's live state, which can still say playing
            // until the lease runs out: this restart is the service's, in the same process, whose load went out before,
            // so T2 leaves the lease alone; a new process hands it back, see the stale-lease test below.)
            assertTrue("still paused: nothing plays here on its own (${describe()})", main { core?.isPlaying != true })
            assertTrue("no hand-over while paused", server.segnoQueues.requestsOf(phone).drop(before).none { it.path == "live/command" && org.json.JSONObject(it.body).optString("action") == "load" })
        }
    }

    /**
     * T2: the old process played and died offline, so Segno still shows this phone playing (requests
     * to the fake under the phone's id stand in for it: a real process death cannot be driven from inside one
     * instrumentation run, and the service restart above keeps the session that sent its load). The new process starts
     * offline, the app is opened, the server comes back: on first contact the phone hands the lease back, paused at the
     * place Segno recorded, with `If-Match` the version of that first view; well before the lease could run out.
     */
    @Test(timeout = 300_000) fun aStalePlayingLeaseOfAnOldProcessIsHandedBackOnFirstContact() {
        FakeSegnoServer().use { server ->
            server.segnoQueues.leaseTtlMs = 600_000 // only the release can end it within this test
            assertTrue(runBlocking { app.sessions.login(server.baseUrl, "synthetic", "synthetic-password") } == null)
            val phone = (app.sessions.state.value as SessionState.Connected).session.deviceId!!
            // The old process, the Connect way (the fake lists no `queues`, so `POST /queues` is 404): `load` here
            // (play_here, the lease), then its holder's playing write at 500 ms. track-1 is ~2.08 s: by first contact (2 s
            // offline and the reconnect later) Segno's extrapolated place is capped at its end, so 500 is the recorded one.
            val segno = server.segnoQueues
            val loaded = org.json.JSONObject(segno.handle(phone, "Synthetic phone", "POST", "live/command", emptyMap(), emptyMap(),
                """{"action":"load","songIds":["track-1","track-2","track-3"],"index":0,"target":"here","commandId":"old-1"}""").body)
            val id = loaded.getString("queueId")
            val lease = mapOf("Segno-Lease" to loaded.getJSONObject("lease").getString("leaseId"))
            assertEquals(200, segno.handle(phone, "Synthetic phone", "PATCH", "queues/$id/playback", emptyMap(), lease,
                """{"kind":"state","state":"playing","positionMs":500}""").status)
            val first = server.segnoQueues.queue(id)!!
            assertEquals("playing", first.state)
            assertEquals(500L, first.positionMs)
            server.goOffline()
            val before = server.segnoQueues.requestsOf(phone).size
            fun releases() = server.segnoQueues.requestsOf(phone).drop(before)
                .filter { it.method == "PATCH" && it.path == "queues/$id/playback" && org.json.JSONObject(it.body).optBoolean("release") }

            connect()
            eventually("playback service") { core != null }
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            Thread.sleep(2_000)
            assertTrue("nothing released while offline", releases().isEmpty())
            server.goOnline()
            eventually("first contact", 90_000) { app.connect.store.state.value.let { it.connected && !it.catchingUp } }
            val contactAt = SystemClock.elapsedRealtime()
            eventually("the stale lease handed back", 10_000) { server.segnoQueues.queue(id)!!.leaseId == null }
            report("10 stale lease", "released ${SystemClock.elapsedRealtime() - contactAt} ms after first contact; ${releases()}")

            val release = releases().single()
            assertEquals(200, release.status)
            assertEquals("If-Match: the version of the first fresh view", "\"${first.version}\"", release.headers["If-Match"])
            val body = org.json.JSONObject(release.body)
            assertEquals("state", body.getString("kind"))
            assertEquals("paused", body.getString("state"))
            assertEquals("the place Segno recorded, not the extrapolated one", 500L, body.getLong("positionMs"))
            val after = server.segnoQueues.queue(id)!!
            assertEquals("paused", after.state)
            assertEquals(500L, after.positionMs)
            assertTrue("nothing plays here (${describe()})", main { core?.isPlaying != true })
        }
    }

    /**
     * Restart while offline: the local copy is restored at the service start and plays. The server comes back
     * while it plays: the phone hands it over, one `load` with its songs, its song (g5) and position,
     * then holds Segno's live queue.
     */
    @Test(timeout = 300_000) fun garageQueueResumesFromTheLocalCopyOfflineAndHandsItOverOnline() {
        FakeSegnoServer().use { server ->
            playIntoTheGarage(server)
            restartService()
            main { media3!!.play() }
            eventually("resumed from the local copy", 30_000) { coreIds().isNotEmpty() }
            assertQueue("8 resumed offline from the local copy")
            report("8b resumed", "index=${main { core!!.currentIndex }} song=${main { core!!.currentEntry?.songId }}")
            assertEquals("at g5, waiting for the connection", "g5", main { core!!.currentEntry?.songId })
            val phone = (app.sessions.state.value as SessionState.Connected).session.deviceId!!
            val before = server.segnoQueues.requestsOf(phone).size
            fun loads() = server.segnoQueues.requestsOf(phone).drop(before)
                .filter { it.path == "live/command" && org.json.JSONObject(it.body).optString("action") == "load" }
            server.goOnline()
            eventually("back online", 90_000) { app.reachability.state.value.link == Link.ONLINE }
            eventually("the hand-over", 30_000) { loads().isNotEmpty() }
            eventually("this phone holds Segno's live queue", 30_000) { app.connect.store.state.value.queue?.lease?.deviceId == phone }
            Thread.sleep(3_000)
            report("9 handed over", "loads=${loads().map { it.body }}; ${describe()}")
            assertEquals("one hand-over load", 1, loads().size)
            val body = org.json.JSONObject(loads().single().body)
            val songs = body.getJSONArray("songIds").let { a -> (0 until a.length()).map { a.getString(it) } }
            assertEquals("the phone's songs", ids, songs)
            assertEquals("the phone's song (g5)", 4, body.getInt("index"))
            assertTrue("its position: $body", body.has("positionMs"))
            assertQueue("9b playing online, the same queue")
        }
    }
}
