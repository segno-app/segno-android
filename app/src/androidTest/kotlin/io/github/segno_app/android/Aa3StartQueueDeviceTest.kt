package io.github.segno_app.android

import android.content.ComponentName
import android.content.Intent
import android.media.session.MediaController as FrameworkController
import android.media.session.MediaSession as FrameworkSession
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.PlaybackService
import io.github.segno_app.core.model.Song
import io.github.segno_app.core.sync.LocalQueueCopy
import io.github.segno_app.core.sync.LocalQueueStore
import io.github.segno_app.core.testing.FakeSegnoServer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import androidx.media3.session.legacy.MediaBrowserCompat as LegacyBrowser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * AA-3 (§10.1): "play music on Segno" without a title (empty voice query) and Android's playback resumption, through
 * the client Android Auto uses (MediaBrowserCompat plus the framework MediaController): the local queue resumes, else the
 * Liked station starts (the fake's `next` hands out album-1, then album-2), else nothing plays. Fake server, synthetic
 * data only.
 */
@UnstableApi
class Aa3StartQueueDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    private val sessions get() = app.sessions
    private val queueDir get() = java.io.File(context.noBackupFilesDir, "queue")
    private var legacy: LegacyBrowser? = null
    private var media3: MediaController? = null
    private var framework: FrameworkController? = null
    /** Every error message the car would have seen (Media3 sends a non-fatal error as a short-lived state), as in Aa8. */
    private val errors = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val callback = object : FrameworkController.Callback() {
        override fun onPlaybackStateChanged(state: android.media.session.PlaybackState?) { state?.errorMessage?.let { errors += it.toString() } }
    }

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

    /** Player state for a failure message (no library data beyond the synthetic fixture). */
    private fun describe(): String = media3?.let { c -> main {
        "playing=${c.isPlaying} state=${c.playbackState} count=${c.mediaItemCount} index=${c.currentMediaItemIndex} " +
            "position=${c.currentPosition} title=${c.mediaMetadata.title} error=${c.playerError?.errorCodeName}"
    } } ?: "no controller"

    @Before fun setup() {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS").close()
        runBlocking { sessions.signOut() }
        queueDir.deleteRecursively()
    }

    @After fun teardown() {
        main {
            framework?.unregisterCallback(callback); framework = null
            legacy?.disconnect(); legacy = null; media3?.let { it.clearMediaItems(); it.release() }; media3 = null
        }
        runBlocking { sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        queueDir.deleteRecursively()
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
    }

    /** Signs in, connects like Auto does, and returns the framework controller (what Auto drives). */
    private fun connect(server: FakeSegnoServer): FrameworkController {
        assertTrue(runBlocking { sessions.login(server.baseUrl, "synthetic", "synthetic-password") } == null)
        awaitIndex(app) // The car's tree is empty until the first snapshot completes (IndexWaits).
        queueDir.deleteRecursively() // No copy from an earlier run or sign-out: each test sets up its own.
        val connected = CompletableFuture<Unit>()
        legacy = main {
            LegacyBrowser(context, ComponentName(context, PlaybackService::class.java), object : LegacyBrowser.ConnectionCallback() {
                override fun onConnected() { connected.complete(Unit) }
                override fun onConnectionFailed() { connected.completeExceptionally(AssertionError("Legacy connection failed")) }
            }, Bundle()).also { it.connect() }
        }
        connected.get(20, TimeUnit.SECONDS)
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        media3 = main { MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }.get(20, TimeUnit.SECONDS)
        val framework = main { FrameworkController(context, legacy!!.sessionToken.token as FrameworkSession.Token).also {
            it.registerCallback(callback, android.os.Handler(android.os.Looper.getMainLooper()))
        } }
        this.framework = framework
        eventually("session actions published") { main { framework.playbackState != null } }
        return framework
    }

    /** The account's local queue copy (`OwnQueueFiles`: `queue/<accountKey>.json`). */
    private fun store(): LocalQueueStore = LocalQueueStore(java.io.File(queueDir,
        (sessions.state.value as io.github.segno_app.android.session.SessionState.Connected).session.accountKey + ".json"))
    private fun title(framework: FrameworkController) = main { framework.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) }
    private fun queueTitles(framework: FrameworkController) = main { framework.queue?.map { it.description.title?.toString() } }

    private fun song(id: String, title: String, album: String = "album-1", albumName: String = "Continuous Signal") =
        Song(id, title, album = albumName, artist = "Synthetic Artist", albumId = album, coverId = "album-1", duration = 2, suffix = "flac", track = 1)

    /** The fake's Liked station, album-1 (Signal One, Signal Two) then album-2 (Colour One). */
    private val stationTitles = listOf("Signal One", "Signal Two", "Colour One")
    private fun stationCalls(server: FakeSegnoServer) = server.segnoMedia.stationRequests.map { it.station to it.exclude.orEmpty() }
    private fun assertNoStationCall(server: FakeSegnoServer) =
        assertEquals("no request to /autodj/", emptyList<String>(), server.segnoMedia.apiRequests.filter { it.contains("autodj/") })
    /** Segno's two picks, the second excluding the first album (F3: Segno Connect `load {stationId}`). */
    private fun assertLikedStationStarted(server: FakeSegnoServer) {
        assertEquals(listOf("liked" to emptyList(), "liked" to listOf("album-1")), stationCalls(server))
        assertNoClientPick(server)
    }
    /** F3 (§7.9.4, §10.1): Segno picks and fills; the phone asks for no album and writes no list, only playback. */
    private fun assertNoClientPick(server: FakeSegnoServer) {
        val api = server.segnoMedia.apiRequests
        assertTrue("no client pick or list write: $api", api.none { it.endsWith("/next") || it.startsWith("POST queues") || it.startsWith("PUT queues") })
    }

    // The synthetic tracks play about 2 s, so positions stay below that and "started" means Play was accepted
    // (playWhenReady), not that audio is still running when the check comes round.

    /** Step 1: our own queue resumes from the player; the pause save writes the local copy. */
    @Test(timeout = 150_000) fun emptyVoiceQueryResumesOurOwnQueue() {
        FakeSegnoServer().use { server ->
            val framework = connect(server)
            assertTrue("no custom car buttons (AA-3 item 4)", main { framework.playbackState?.customActions.orEmpty().isEmpty() })
            main { framework.transportControls.playFromMediaId("album/album-1", null) }
            eventually("album playing") { main { media3!!.mediaItemCount == 2 && media3!!.isPlaying } }
            main { media3!!.seekTo(1, 1_200); media3!!.pause() }
            // The pause save writes the local copy (queue, index, position).
            eventually("local copy written at the pause") { store().read()?.let { it.currentIndex == 1 && it.positionMs in 1_100..1_300 } == true }
            val copy = store().read()!!
            assertEquals(listOf("track-1", "track-2"), copy.entries.map { it.songId })
            assertEquals("Signal Two", copy.entries[1].title)

            // In the player: the empty request resumes it where it is, without rebuilding the queue.
            val timelineChanges = java.util.concurrent.atomic.AtomicInteger()
            val listener = object : androidx.media3.common.Player.Listener {
                override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) { timelineChanges.incrementAndGet() }
            }
            main { media3!!.addListener(listener) }
            main { framework.transportControls.playFromSearch("", Bundle()) }
            eventually("own queue resumed from the player") {
                main { media3!!.playWhenReady && media3!!.currentMediaItemIndex == 1 && media3!!.mediaItemCount == 2 && media3!!.currentPosition >= 1_100 }
            }
            main { media3!!.removeListener(listener) }
            assertEquals("the player's queue was not rebuilt", 0, timelineChanges.get())
            assertNoStationCall(server)
            main { media3!!.pause() }
            // Under Segno Connect a cleared player empties Segno's live queue and an online Play never uses the local copy;
            // the copy plays only offline (playbackResumptionPlaysTheLocalCopyOffline).
        }
    }

    /** No local queue: the Liked station's first two albums, in order. */
    @Test(timeout = 120_000) fun emptyVoiceQueryWithoutOwnQueueStartsTheLikedStation() {
        FakeSegnoServer().use { server ->
            val framework = connect(server)
            main { framework.transportControls.playFromSearch("", Bundle()) }
            eventually("the Liked station playing") { main { media3!!.isPlaying && media3!!.mediaItemCount == 3 } }
            assertEquals(stationTitles, queueTitles(framework))
            assertLikedStationStarted(server)
            // Playback started, so the queue is saved (last played wins): a plain local queue.
            eventually("started request saved as the local copy") { store().read()?.entries?.size == 3 }
            main { framework.transportControls.pause() }
        }
    }

    /** Resumption (Play on an empty player, as Auto's resume card or Bluetooth sends it): our own queue from the local copy, offline. */
    @Test(timeout = 120_000) fun playbackResumptionPlaysTheLocalCopyOffline() {
        FakeSegnoServer().use { server ->
            val framework = connect(server)
            store().write(LocalQueueCopy(listOf(song("track-2", "Signal Two"), song("track-3", "Colour One", "album-2", "Colour Study")).map { s ->
                LocalQueueCopy.Entry(s.id, s.title, s.artistName, s.album.orEmpty(), s.albumId, s.coverId, 1, durationMs = 90_000, formatName = "FLAC")
            }, 1, 7_000))
            server.goOffline()
            assertEquals(0, main { media3!!.mediaItemCount })
            main { framework.transportControls.play() }
            eventually("local copy restored without the server") {
                main { media3!!.mediaItemCount == 2 && media3!!.currentMediaItemIndex == 1 } && title(framework) == "Colour One"
            }
            assertEquals(listOf("Signal Two", "Colour One"), queueTitles(framework))
            assertTrue("at the saved position", main { media3!!.currentPosition } >= 6_500)
            assertEquals("no station call", emptyList<Any>(), stationCalls(server))
            main { framework.transportControls.pause() }
            server.goOnline()
        }
    }

    /** A real Play on an empty player without a local queue starts the Liked station too. */
    @Test(timeout = 120_000) fun playbackResumptionWithoutOwnQueueStartsTheLikedStation() {
        FakeSegnoServer().use { server ->
            val framework = connect(server)
            assertEquals(0, main { media3!!.mediaItemCount })
            main { framework.transportControls.play() }
            eventually("the Liked station queued") { main { media3!!.mediaItemCount == 3 } }
            assertEquals(stationTitles, queueTitles(framework))
            assertLikedStationStarted(server)
            main { framework.transportControls.pause() }
        }
    }

    /** [parent]'s children as the car loads them (legacy browser, as Auto does). */
    private fun children(parent: String): List<LegacyBrowser.MediaItem> {
        val loaded = CompletableFuture<List<LegacyBrowser.MediaItem>>()
        main { legacy!!.subscribe(parent, Bundle(), object : LegacyBrowser.SubscriptionCallback() {
            override fun onChildrenLoaded(parentId: String?, children: MutableList<LegacyBrowser.MediaItem>?, options: Bundle?) {
                loaded.complete(children.orEmpty())
            }
            override fun onChildrenLoaded(parentId: String?, children: MutableList<LegacyBrowser.MediaItem>?) {
                loaded.complete(children.orEmpty())
            }
        }) }
        return loaded.get(20, TimeUnit.SECONDS).also { main { legacy!!.unsubscribe(parent) } }
    }
    private fun childIds(parent: String) = children(parent).map { it.mediaId.orEmpty() }
    private fun customActions(framework: FrameworkController) = main { framework.playbackState?.customActions.orEmpty().map { it.action } }

    /**
     * Auto's tabs are Home, DJs, Playlists, Queues; the DJs tab lists the stations in the
     * server's order ("Calm DJ"), Home has no DJ rows; a row starts that station.
     */
    @Test(timeout = 120_000) fun aRowOnTheCarsDjsTabStartsThatStation() {
        FakeSegnoServer().use { server ->
            val framework = connect(server)
            assertEquals(listOf("home", "djs", "playlists", "queues"), childIds("root"))
            val djs = children("djs")
            assertEquals(listOf("station/unlistened", "station/liked", "station/calm", "station/energy"), djs.map { it.mediaId })
            assertEquals("Calm DJ", djs[2].description.title?.toString())
            assertTrue("playable rows", djs.all { it.isPlayable })
            val home = childIds("home")
            assertTrue("Home is the shelves: $home", home.isNotEmpty() && home.none { it.startsWith("station/") })
            main { framework.transportControls.playFromMediaId("station/calm", null) }
            eventually("the Calm station queued") { main { media3!!.mediaItemCount == 3 } }
            assertEquals(stationTitles, queueTitles(framework))
            assertEquals(listOf("calm" to emptyList(), "calm" to listOf("album-1")), stationCalls(server))
            assertNoClientPick(server)
            main { framework.transportControls.pause() }
        }
    }

    /**
     * Under Segno Connect (§2.5): the car's Queues tab is the phone's Queues list. The Mac holds the live
     * queue: its row says "Playing on Mac" and is not playable. Any other queue is a playable row; a tap `switch`es to it
     * with `target: here`, so the queue comes to this phone (which then holds its lease).
     */
    @Test(timeout = 180_000) fun aRowOnTheCarsQueuesTabPlaysThatQueueHere() {
        queuesServer().use { server ->
            server.segnoQueues.leaseTtlMs = 600_000 // the Mac's hold must outlast the sign-in and the reads
            fun macLoads(name: String, vararg songs: String): String {
                val body = org.json.JSONObject().put("action", "load").put("name", name).put("songIds", org.json.JSONArray(songs.toList())).toString()
                val answer = server.segnoQueues.handle("mac-1", "Mac", "POST", "live/command", emptyMap(), emptyMap(), body)
                assertEquals("the Mac's load: ${answer.body}", 200, answer.status) // Connect v2: 200 { live }
                return org.json.JSONObject(answer.body).getJSONObject("live").getString("liveQueueId")
            }
            val idle = macLoads("Idle queue", "track-1", "track-2")
            // The Mac's second load is the live queue it holds; the first is left without a lease.
            val busy = macLoads("Busy queue", "track-3")
            assertEquals("mac-1", server.segnoQueues.queue(busy)!!.leaseDevice)
            assertEquals(null, server.segnoQueues.queue(idle)!!.leaseDevice)
            val framework = connect(server)
            val phone = (sessions.state.value as io.github.segno_app.android.session.SessionState.Connected).session.deviceId!!
            var rows = emptyList<LegacyBrowser.MediaItem>()
            eventually("both queues listed", 30_000) { rows = children("queues"); rows.size == 2 }
            val byId = rows.associateBy { it.mediaId }
            assertTrue("the idle queue plays here", byId.getValue("queue/$idle").isPlayable)
            assertTrue("the Mac's live queue is not offered", !byId.getValue("queue/$busy").isPlayable)
            assertTrue("it says where it plays: ${byId.getValue("queue/$busy").description.subtitle}",
                byId.getValue("queue/$busy").description.subtitle.toString().startsWith("Playing on Mac"))
            main { framework.transportControls.playFromMediaId("queue/$idle", null) }
            eventually("the idle queue plays here", 30_000) {
                main { media3!!.isPlaying && (0 until media3!!.mediaItemCount).map { media3!!.getMediaItemAt(it).mediaId } == listOf("song/track-1", "song/track-2") }
            }
            eventually("leased here") { server.segnoQueues.queue(idle)!!.leaseDevice == phone }
            assertTrue("no error told: $errors", errors.isEmpty())
            main { framework.transportControls.pause() }
        }
    }

    /**
     * The fake with 8 s tones for the songs the queues hold (as Sg9aQueueLinkDeviceTest). `queues: 3` because the car's
     * Queues tab reads the list (`GET /queues`), which the fake answers only then (FakeSegnoServer leaves it unset).
     */
    private fun queuesServer() = FakeSegnoServer().apply {
        val tracks = listOf("track-1" to "album-1", "track-2" to "album-1", "track-3" to "album-2")
        segnoQueues.level = 3
        segnoMedia.originalOverrides = tracks.mapIndexed { i, (id, _) -> id to (tone(8, 330 + 60 * i) to "audio/wav") }.toMap()
        tracks.forEach { (id, album) -> segnoQueues.songs[id] = io.github.segno_app.core.testing.FakeSegnoQueues.Song(id, id, album, album, 8_000) }
    }

    private fun tone(seconds: Int, hz: Int): ByteArray {
        val rate = 8_000; val frames = rate * seconds
        val buffer = java.nio.ByteBuffer.allocate(44 + frames * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + frames * 2).put("WAVE".toByteArray())
        buffer.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(frames * 2)
        for (i in 0 until frames) buffer.putShort((1_500 * kotlin.math.sin(2 * Math.PI * hz * i / rate)).toInt().toShort())
        return buffer.array()
    }

    /**
     * Car station row rule 1: the car's row of the station that already plays hands the player's queue back: no new
     * `next` call, the same queue and song.
     */
    @Test(timeout = 120_000) fun theRunningStationsRowInTheCarKeepsItsQueue() {
        FakeSegnoServer().use { server ->
            val framework = connect(server)
            main { framework.transportControls.playFromMediaId("station/calm", null) }
            eventually("the Calm station queued") { main { media3!!.mediaItemCount == 3 } }
            main { framework.transportControls.pause() }
            eventually("paused") { main { !media3!!.isPlaying } }
            fun entryIds() = main { (0 until media3!!.mediaItemCount).map { media3!!.getMediaItemAt(it).mediaMetadata.extras?.getString("queueEntryId") } }
            // The install after the load's answer can replace the entries: read them once unchanged for 500 ms (the flake).
            var ids = entryIds()
            eventually("the entry ids settled") { SystemClock.sleep(500); val now = entryIds(); (now == ids).also { ids = now } }
            val current = main { media3!!.currentMediaItemIndex }
            main { framework.transportControls.playFromMediaId("station/calm", null) }
            // Paused as soon as it plays again (~2 s songs): it stays in album-1, so Segno prunes no album before the
            // current one (FakeSegnoQueues.stationRules) and the queue handed back starts with the same entries.
            eventually("plays again") { main { media3!!.isPlaying } }
            main { framework.transportControls.pause() }
            // No new start: one `load {stationId}` and its first pick (empty `exclude`). Segno's own refill when the
            // holder's track write enters the last album (§7.9.5) is a third pick, not a start (F3 rerun).
            assertEquals("no new start", 1, server.segnoQueues.requests.count { it.path.endsWith("live/command") && it.body.contains("\"stationId\"") })
            assertEquals("no new first pick", 1, stationCalls(server).count { it.first == "calm" && it.second.isEmpty() })
            assertEquals("the same queue", ids, entryIds().take(ids.size))
            assertTrue("the same song or later", main { media3!!.currentMediaItemIndex } >= current)
        }
    }

    /** Dislike and Skip album are car buttons only while a station plays, and they send the §10.1 requests. */
    @Test(timeout = 150_000) fun theCarsStationButtonsWorkAndAreAbsentOnAPlainQueue() {
        FakeSegnoServer().use { server ->
            server.segnoMedia.stationOnlyAlbums = listOf(io.github.segno_app.core.testing.SyntheticLibrary.stationOnlyAlbum)
            server.segnoMedia.stationAlbums = listOf("album-1", "album-2", "album-3")
            val framework = connect(server)
            main { framework.transportControls.playFromMediaId("album/album-1", null) }
            eventually("album playing") { main { media3!!.mediaItemCount == 2 } }
            main { framework.transportControls.pause() }
            SystemClock.sleep(1_000)
            assertEquals("plain queue: the standard transport", emptyList<String>(), customActions(framework))
            main { framework.transportControls.playFromMediaId("station/liked", null) }
            eventually("the Liked station queued") { main { media3!!.mediaItemCount == 3 } }
            main { framework.transportControls.pause() }
            eventually("station buttons (media3 preferences ${main { media3!!.mediaButtonPreferences.map { it.sessionCommand?.customAction } }}, legacy ${customActions(framework)})") { customActions(framework).toSet() == setOf(io.github.segno_app.android.playback.DISLIKE_ALBUM, io.github.segno_app.android.playback.SKIP_ALBUM) }
            // Skip album: album-1 goes, `next` with skipped = album-1 brings album-3.
            main { framework.transportControls.sendCustomAction(io.github.segno_app.android.playback.SKIP_ALBUM, Bundle()) }
            eventually("album-1 skipped") { queueTitles(framework) == listOf("Colour One", "Light One") }
            eventually("next with skipped") { server.segnoMedia.stationRequests.any { it.skipped == "album-1" } }
            val before = server.segnoMedia.stationRequests.size
            // The dislike: Segno records it for the playing album (F3, §7.9.5 `dislike`; the phone sends no PUT), no `skipped` afterwards.
            main { framework.transportControls.sendCustomAction(io.github.segno_app.android.playback.DISLIKE_ALBUM, Bundle()) }
            eventually("dislike recorded") { server.segnoMedia.dislikes["liked"]?.contains("album-2") == true }
            assertEquals(setOf("album-2"), server.segnoMedia.dislikes["liked"]?.toSet())
            assertTrue("no PUT from the phone", server.segnoMedia.dislikeRequests.isEmpty())
            // The next album plays.
            eventually("album-2 gone, album-3 plays") { queueTitles(framework) == listOf("Light One") && title(framework) == "Light One" }
            SystemClock.sleep(1_000)
            assertTrue("no skipped on the dislike's next", server.segnoMedia.stationRequests.drop(before).all { it.skipped == null })
            main { framework.transportControls.pause() }
            // Leaving the station: the buttons go.
            main { framework.transportControls.playFromMediaId("album/album-1", null) }
            eventually("buttons gone on the plain queue") { customActions(framework).isEmpty() && main { media3!!.mediaItemCount == 2 } }
            main { framework.transportControls.pause() }
        }
    }
}
