package io.github.segno_app.android

import android.content.Intent
import android.system.ErrnoException
import android.system.Os
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.cache.AndroidFreeSpace
import io.github.segno_app.android.playback.*
import io.github.segno_app.core.cache.*
import io.github.segno_app.core.playback.PlaybackController
import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.testing.FakeSegnoServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * CA-3 on a nearly full phone (docs/requirements.md §3), on the REAL disk of the secondary test emulator, not
 * [io.github.segno_app.core.testing.FakeFreeSpace]. Synthetic tracks from the on-device fake server.
 *
 * Safety:
 *  - Secondary only. On any other role (or without a role) every test fails in [onlySecondary] with a REFUSED message, so the
 *    runner fails; nothing else runs. No system settings are touched (nothing here spells a settings command).
 *  - The disk is filled with one test-owned file, [Filler], inside the app-under-test's files dir (the test runs in that process; NOT cacheDir, whose
 *    files Android counts as clearable free space), so uninstalling the isolated test package (the runner always does)
 *    removes it even if the process dies. It is deleted at the start of every test, in
 *    `finally`, and in [After]. Its size is measured, never assumed: it grows in bounded steps toward a target and refuses to
 *    leave less than [MIN_ABOVE_FLOOR] above Android's own low-storage floor (`getAllocatableBytes` = free minus that floor).
 *  - Every wait is bounded; each test has a hard timeout, and the whole class stays well under 10 minutes.
 */
class Ca3NearFullDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val app get() = context.applicationContext as SegnoApp
    private val musicRoot get() = File(context.noBackupFilesDir, "music").apply { mkdirs() }
    private val filler by lazy { Filler(File(context.filesDir, FILLER_NAME), AndroidFreeSpace(context, musicRoot), musicRoot) }
    private val day = CacheRules.DAY_MS

    @Before fun onlySecondary() {
        val args = InstrumentationRegistry.getArguments()
        val role = args.getString("segnoTargetRole"); val serial = args.getString("segnoTargetSerial")
        if (role != "secondary" || serial == "emulator-5556") {
            val message = "REFUSED: Ca3NearFullDeviceTest fills the disk and runs on the secondary test emulator only " +
                "(scripts/with-lock.sh device:secondary ...; got role=$role). Nothing was changed."
            instrumentation.sendStatus(0, android.os.Bundle().apply { putString("nearFull", message) })
            fail(message)
        }
        filler.delete() // a leftover from a crashed run
    }

    @After fun cleanUpFiller() { File(context.filesDir, FILLER_NAME).delete() }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    private fun eventually(what: String, timeoutMs: Long = 30_000, check: () -> Boolean) {
        val until = System.nanoTime() + timeoutMs * 1_000_000
        var guard = 0
        while (guard++ < 4_000) {
            var ok = false
            instrumentation.runOnMainSync { ok = check() }
            if (ok) return
            if (System.nanoTime() > until) break
            Thread.sleep(50)
        }
        fail("Timed out: $what")
    }
    private fun shown(value: String) = compose.onAllNodesWithText(value, substring = true, ignoreCase = true)
        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    /**
     * Every song a test seeds or plays is in the index before the sign-in (the reconcile evicts a copy of a song
     * the index lacks, and read-ahead skips a song without its index `contentHash`): the kept album is the synthetic album-1
     * (track-1, track-2), the loose `nf-*` songs and, with [playing], the played ones are override rows in album-2.
     */
    private fun start(server: FakeSegnoServer, policy: CachePolicy, playing: Boolean = false) {
        server.segnoMedia.overrideAlbum = "album-2"
        server.segnoMedia.originalOverrides = listOf("nf-old", "nf-new", "nf-u").associateWith { "fLaC".toByteArray() to "audio/flac" } +
            (if (playing) (wave() to "audio/wav").let { shared -> trackIds.associateWith { shared } } else emptyMap())
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        runBlocking { app.sessions.signOut() }
        context.stopService(Intent(context, PlaybackService::class.java))
        app.freeSpaceOverride = null // the real disk
        // Earlier tests leave music of other (fake) servers behind and the app sweeps it lazily: that would free disk space in the
        // middle of a test and make a track fit that should not. Start from an empty music folder (this is the isolated test package's own).
        musicRoot.listFiles().orEmpty().forEach { it.deleteRecursively() }
        settleFreeSpace()
        // Registered before sign-in: the UI binds the service right after login, and only the service that starts after this reports its controller.
        created.set(null); PlaybackDiagnostics.controllerCreated = { created.set(it) }
        compose.runOnIdle { compose.activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        val previous = app.offlineLibrary.value
        assertNull(runBlocking { app.sessions.login(server.baseUrl, "synthetic", server.password) })
        compose.waitUntil(20_000) { app.offlineLibrary.value.let { it != null && it !== previous } &&
            app.trackCache?.directory?.name == (app.sessions.state.value as? io.github.segno_app.android.session.SessionState.Connected)?.session?.accountKey }
        app.cacheSettings.setPolicy(policy)
        awaitIndex(app)
    }
    /**
     * Deleted files give their space back to the filesystem lazily (seconds, tens of MB): a measure taken too early drifts up
     * during the scenario. Waits (at most 40 s) until the free space has not moved by 1 MB for 4 s.
     */
    private fun settleFreeSpace() {
        var last = musicRoot.usableSpace; var stableSince = System.nanoTime()
        repeat(80) {
            Thread.sleep(500)
            val now = musicRoot.usableSpace
            if (kotlin.math.abs(now - last) > 1_000_000) { last = now; stableSince = System.nanoTime() }
            else if (System.nanoTime() - stableSince > 4_000_000_000L) return
        }
    }
    private fun finish() {
        runCatching { app.offlineLibrary.value?.let { runBlocking { it.acknowledgeRemoved() } } }
        app.cacheSettings.setPolicy(CachePolicy.DEFAULT)
        PlaybackDiagnostics.controllerCreated = null
        context.stopService(Intent(context, PlaybackService::class.java))
        runBlocking { app.sessions.signOut() }
        app.freeSpaceOverride = null
    }
    /** Read-ahead downloads only on proper Wi-Fi in originals; otherwise the window would fetch Opus estimates and this test means nothing. */
    private fun requireWifi() {
        val state = app.network.state.value
        assertTrue("Near-full read-ahead checks need the emulator on unmetered Wi-Fi: ${state}", CacheFormatPolicy.addsDownload(state))
    }
    /** A cached copy of index song [id] with its index `contentHash` (the reconcile keeps it). */
    private fun seed(id: String, bytes: Int, daysAgo: Int = 0) = runBlocking { withContext(Dispatchers.IO) {
        val cache = app.trackCache!!
        val hash = indexContentHash(app.library, id)
        cache.begin(TrackKey(id, StreamFormat.RAW))!!.use {
            it.output.write("fLaC".toByteArray() + ByteArray(bytes - 4))
            it.commit(meta = TrackMeta(id, "Synthetic", "Synthetic"), addedAt = cache.now() - daysAgo * day, contentHash = hash)
        }
    } }
    private fun keep(key: String, vararg ids: String) = runBlocking { withContext(Dispatchers.IO) {
        app.trackCache!!.renew(KeptItem(key, ids.map { KeptTrack(it) }, "Glass Orchard"))
    } }
    private fun report(line: String) = instrumentation.sendStatus(0, android.os.Bundle().apply { putString("nearFull", line) })
    private fun state(cache: TrackCache) = "records=${cache.records().map { it.songId to it.bytes / 1_000_000 }} " +
        "files=${cache.directory.listFiles().orEmpty().map { it.name.take(6) to it.length() / 1_000_000 }.filter { it.second > 0 }} " +
        "cacheDir=${context.cacheDir.walkTopDown().sumOf { it.length() } / 1_000_000}MB ${filler.describe()}"
    /** A 24 MB stereo 44.1 kHz PCM WAV (about 136 s, 176 KB/s = the cache's 1411 kbit/s estimate), quiet 100 Hz tone. */
    private fun wave(): ByteArray {
        val frames = 6_000_000
        val buffer = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + frames * 4).put("WAVEfmt ".toByteArray()).putInt(16)
        buffer.putShort(1).putShort(2).putInt(44_100).putInt(176_400).putShort(4).putShort(16)
        buffer.put("data".toByteArray()).putInt(frames * 4)
        val period = ShortArray(441) { (kotlin.math.sin(it * 2 * Math.PI / 441) * 400).toInt().toShort() }
        repeat(frames) { val v = period[it % 441]; buffer.putShort(v); buffer.putShort(v) }
        return buffer.array()
    }
    private val created = java.util.concurrent.atomic.AtomicReference<PlaybackController?>()
    private val trackIds = listOf("nf-p1", "nf-p2", "nf-p3")
    private fun entry(id: String) = QueueEntry(id, title = id, durationMs = 136_000, formatName = "FLAC")

    /** Sets up the playing queue on the real service; returns the controller state holder. */
    private class Playing(val core: PlaybackController, val connection: PlaybackConnection, val player: androidx.media3.session.MediaController)

    /** Plays [trackIds] (served since [start] with `playing`: one 24 MB array for all three, the instrumentation heap is only 192 MB). */
    private fun play(): Playing {
        var connection: PlaybackConnection? = null
        compose.runOnIdle { connection = PlaybackConnection(context) }
        val player = connection!!.controller.get(15, TimeUnit.SECONDS)
        compose.runOnIdle {
            player.setMediaItems(trackIds.map { SegnoPlayer.mediaItem(entry(it)) })
            player.prepare(); player.play()
        }
        eventually("the playback controller exists", 20_000) { created.get() != null }
        return Playing(created.get()!!, connection!!, player)
    }
    private fun streamsCleanly(p: Playing, index: Int, forMs: Long = 4_000) {
        eventually("track $index plays", 60_000) { p.core.currentIndex == index && p.core.state.value.isActuallyPlaying }
        var from = 0L
        instrumentation.runOnMainSync { from = p.core.positionMs }
        eventually("position moves by ${forMs / 1000} s", 40_000) { p.core.positionMs >= from + forMs && p.core.state.value.isActuallyPlaying }
        instrumentation.runOnMainSync {
            assertNull("No playback failure", p.core.state.value.failure)
            assertTrue("No failed entry: ${p.core.state.value.entryFailures}", p.core.state.value.entryFailures.isEmpty())
        }
    }
    private fun noErrorUi() {
        filler.guardError?.let { throw AssertionError("filler guard failed", it) }
        for (word in listOf("Couldn't", "Not enough space", "Make room", "error", "failed")) assertFalse("No '$word' on screen", shown(word))
    }
    private fun closePlayback(p: Playing) { compose.runOnIdle { p.player.clearMediaItems(); p.connection.close() } }

    // ---- the tests ----------------------------------------------------------------------------------------------------

    /**
     * §2 item 1 + §3: below the line, maintenance deletes what is not kept first, earliest keep-until first, and only when
     * that is not enough a kept album, whole, with the one notice. Line 1 GB (the lowest setting), real free space.
     */
    @Test(timeout = 260_000) fun belowTheLineMusicNotKeptGoesFirstAndKeptAlbumsOnlyWhenNothingElseIsLeft() {
        val line = 1_000_000_000L
        FakeSegnoServer().use { server ->
            try {
                start(server, CachePolicy.DEFAULT.copy(keepFreeBytes = line))
                val cache = app.trackCache!!; val library = app.offlineLibrary.value!!
                seed("nf-old", 30_000_000, daysAgo = 2); seed("nf-new", 30_000_000, daysAgo = 1)
                seed("track-1", 10_000_000, daysAgo = 1); seed("track-2", 10_000_000, daysAgo = 1)
                keep("album/album-1", "track-1", "track-2")
                // 25 MB under the line: the older loose track (30 MB) is enough.
                filler.leaveUsable(line - 25_000_000)
                report("A1 ${filler.describe()}")
                runBlocking { library.maintain() }
                assertFalse("Oldest not-kept track goes first", cache.contains("nf-old"))
                assertTrue("The newer not-kept track stays while the line is met", cache.contains("nf-new"))
                assertTrue("Kept album untouched", cache.isAdded("album/album-1") && cache.contains("track-1") && cache.contains("track-2"))
                assertNull("No notice: no kept music left", library.removedForSpace.value)
                assertTrue("Line met again: ${filler.describe()}", filler.usable() >= line - 3_000_000)
                // 40 MB under the line: the other loose track (30 MB) is not enough, so the kept album (20 MB) goes, whole.
                filler.leaveUsable(line - 40_000_000)
                report("A2 ${filler.describe()}")
                runBlocking { library.maintain() }
                assertFalse(cache.contains("nf-new"))
                // Kept music waits one tick after the app's own delete; the next pass takes the album.
                assertTrue("Kept album waits a tick", cache.isAdded("album/album-1"))
                Thread.sleep(61_000)
                runBlocking { library.maintain() }
                assertFalse("Kept album leaves whole", cache.isAdded("album/album-1") || cache.contains("track-1") || cache.contains("track-2"))
                val notice = library.removedForSpace.value
                assertNotNull("One calm notice", notice)
                assertEquals(listOf("Glass Orchard"), notice!!.titles)
                assertTrue("Line met again: ${filler.describe()}", filler.usable() >= line - 3_000_000)
            } finally { finish(); filler.delete() }
        }
    }

    /** §2.1 item 2: room for exactly one track: the current one is read ahead, the rest streams, kept music is never the price. */
    @Test(timeout = 220_000) fun readAheadFetchesOnlyWhatFitsAndNeverDeletesKeptMusic() {
        FakeSegnoServer().use { server ->
            var playing: Playing? = null
            try {
                start(server, CachePolicy.DEFAULT, playing = true); requireWifi()
                runBlocking { app.cacheSettings.setTracksAhead(2) }
                val cache = app.trackCache!!; val library = app.offlineLibrary.value!!
                seed("nf-u", 3_000_000, daysAgo = 1); seed("track-1", 3_000_000); seed("track-2", 3_000_000)
                keep("album/album-1", "track-1", "track-2")
                filler.leaveAllocatable(32_000_000) // one 24 MB track fits; a second one does not, with or without the loose 3 MB track
                Thread.sleep(1_500); filler.leaveAllocatable(32_000_000); filler.holdAllocatable()
                report("B2 ${filler.describe()}")
                playing = play()
                streamsCleanly(playing, 0, 3_000)
                eventually("the current track is read ahead", 90_000) { cache.contains("nf-p1") }
                report("B2 p1 cached: ${state(cache)}")
                Thread.sleep(8_000)
                report("B2 after 8 s: ${state(cache)}") // the next two get their turns and find no room
                assertFalse("The second track does not fit: streamed only", cache.contains("nf-p2"))
                assertFalse(cache.contains("nf-p3"))
                assertTrue("Kept album never deleted by read-ahead", cache.isAdded("album/album-1") && cache.contains("track-1") && cache.contains("track-2"))
                assertNull("Read-ahead gives no notice and takes no kept set", library.removedForSpace.value)
                assertTrue("Below the 5 GB line, above Android's floor: ${filler.describe()}", filler.allocatable() > 0)
                streamsCleanly(playing, 0, 2_000)
                noErrorUi()
                compose.runOnIdle { playing.player.seekToNextMediaItem() }
                streamsCleanly(playing, 1, 3_000)
                val held = trackIds.filter { cache.contains(it) }
                report("B2 after the skip: ${state(cache)}")
                assertFalse("p2/p3 must not be read ahead (cached=$held, ${filler.describe()})", cache.contains("nf-p2") || cache.contains("nf-p3"))
                assertTrue(cache.isAdded("album/album-1"))
            } finally { playing?.let { runCatching { closePlayback(it) } }; runBlocking { app.cacheSettings.setTracksAhead(4) }; finish(); filler.delete() }
        }
    }

    // ---- the filler ---------------------------------------------------------------------------------------------------

    /**
     * One file that takes up disk space. [leaveUsable] / [leaveAllocatable] resize it (posix_fallocate to grow, truncate to
     * shrink, zero-fill fallback) in measured, bounded steps until the volume's usable / allocatable bytes are within
     * [TOLERANCE] of the target. Allocatable = free space minus Android's low-storage floor, so a target of 12 MB leaves the
     * phone 12 MB above that floor; targets below [MIN_ABOVE_FLOOR] are refused.
     */
    private class Filler(val file: File, private val space: AndroidFreeSpace, private val dir: File) {
        fun usable() = dir.usableSpace
        fun allocatable() = space.allocatableBytes()
        fun size() = if (file.exists()) file.length() else 0L
        fun describe() = "filler=${size() / 1_000_000}MB usable=${usable() / 1_000_000}MB allocatable=${allocatable() / 1_000_000}MB"
        fun delete() { stopGuard(); file.delete() }

        @Volatile private var guard: Thread? = null
        @Volatile var guardError: Throwable? = null
        /**
         * Keeps the free space from RISING while a scenario runs (the emulator frees small amounts by itself: dexopt leftovers, logs).
         * The ceiling only ever goes down (a download used space: fine); whenever allocatable climbs above it by more than [TOLERANCE]
         * the filler grows by the difference. At most [GUARD_ITERATIONS] x 150 ms; the MIN_ABOVE_FLOOR check of [leave] still applies.
         */
        fun holdAllocatable() {
            stopGuard()
            guard = Thread {
                try {
                    var ceiling = allocatable()
                    repeat(GUARD_ITERATIONS) {
                        if (Thread.currentThread().isInterrupted) return@Thread
                        val now = allocatable()
                        if (now < ceiling) ceiling = now
                        else if (now - ceiling > TOLERANCE) synchronized(this) { resizeBy(now - ceiling) }
                        Thread.sleep(150)
                    }
                } catch (_: InterruptedException) {
                } catch (e: Throwable) { guardError = e }
            }.also { it.isDaemon = true; it.start() }
        }
        fun stopGuard() { guard?.let { it.interrupt(); it.join(2_000) }; guard = null }
        private fun resizeBy(diff: Long) {
            // A scenario may legitimately use the room down to a few MB (a download); the guard only gives back what rose, never below 3 MB.
            if (allocatable() - diff >= GUARD_FLOOR) resize(size() + diff)
        }
        fun leaveUsable(target: Long) = leave(::usable, target, "usable")
        fun leaveAllocatable(target: Long) {
            check(target >= MIN_ABOVE_FLOOR) { "refusing to leave less than ${MIN_ABOVE_FLOOR / 1_000_000} MB above Android's floor" }
            leave(::allocatable, target, "allocatable")
        }

        private fun leave(measure: () -> Long, target: Long, what: String) {
            file.parentFile!!.mkdirs()
            for (step in 0 until MAX_STEPS) {
                val diff = measure() - target                     // > 0: the phone has more room than wanted: grow the filler
                if (kotlin.math.abs(diff) <= TOLERANCE) return
                val size = size() + diff
                check(size >= 0) { "cannot reach $what=$target: the phone has less than that without the filler" }
                // Never step below the floor margin, whatever the target says (a wrong measure must not hurt the emulator).
                check(diff <= 0 || allocatable() - diff >= MIN_ABOVE_FLOOR) { "refusing: this step would leave under ${MIN_ABOVE_FLOOR / 1_000_000} MB above Android's floor" }
                resize(size)
            }
            fail("Could not reach $what=${target / 1_000_000}MB in $MAX_STEPS steps: ${describe()}")
        }

        private fun resize(size: Long) {
            RandomAccessFile(file, "rw").use { raf ->
                if (size <= raf.length()) { raf.setLength(size); raf.fd.sync(); return }
                try { Os.posix_fallocate(raf.fd, 0, size) }
                catch (_: ErrnoException) {                       // no fallocate on this filesystem: write zeros in 8 MB chunks
                    val chunk = ByteArray(8 shl 20)
                    raf.seek(raf.length())
                    while (raf.length() < size) raf.write(chunk, 0, minOf(chunk.size.toLong(), size - raf.length()).toInt())
                }
                raf.fd.sync()
            }
        }
    }

    private companion object {
        const val FILLER_NAME = "ca3-near-full-filler.bin"
        const val MIN_ABOVE_FLOOR = 10_000_000L
        const val TOLERANCE = 3_000_000L
        const val MAX_STEPS = 12
        const val GUARD_ITERATIONS = 1_200
        const val GUARD_FLOOR = 3_000_000L
    }
}
