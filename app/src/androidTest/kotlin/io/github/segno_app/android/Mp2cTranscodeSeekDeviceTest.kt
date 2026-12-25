package io.github.segno_app.android

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.*
import io.github.segno_app.core.playback.*
import io.github.segno_app.core.testing.FakeSegnoServer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * MP-2c: seeks inside an uncached, unseekable Opus transcode (chunked, like a fresh transcode). A seek past the
 * buffer opens the stream again at the target (§6.1: Segno's `offsetMs`, exact ms); a reopened stream ends gaplessly,
 * and a reopen pending at a track end stays in its track. MP-2d/MP-3: the fades of a seek and a pause.
 * Fixtures: tools/mp-2b/generate.sh (a 16 s chirp as an Opus 128 transcode from 0 and from the target).
 */
@UnstableApi
class Mp2cTranscodeSeekDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun asset(name: String) = instrumentation.context.assets.open("mp2b/$name").use { it.readBytes() }

    private class Capture : TeeAudioProcessor.AudioBufferSink {
        val bytes = ByteArrayOutputStream()
        @Volatile var frames = 0
        /** The frame count at each flush: a new stream's audio starts at the last one before it. */
        val flushedAt = java.util.concurrent.CopyOnWriteArrayList<Int>()
        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            flushedAt += frames
            assertEquals(2, channelCount); assertEquals(C.ENCODING_PCM_16BIT, encoding); assertEquals(48_000, sampleRateHz)
        }
        override fun handleBuffer(buffer: ByteBuffer) {
            val chunk = ByteArray(buffer.remaining()); buffer.get(chunk)
            synchronized(bytes) { bytes.write(chunk) }
            frames += chunk.size / 4
        }
        fun pcm(): ShortArray {
            val raw = synchronized(bytes) { bytes.toByteArray() }
            return ShortArray(raw.size / 2).also { ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it) }
        }
    }

    /** The session's seam over the fake's stream endpoint (`&offsetMs=`, a server that lists `transcode`). */
    private fun resolver(server: FakeSegnoServer) = io.github.segno_app.core.testing.UrlMedia.of(server)

    private class Run(val capture: Capture, val engine: ExoAudioEngine, val playing: CountDownLatch, val ended: CountDownLatch) {
        @Volatile var failure: PlaybackFailure? = null
        val advanced = CountDownLatch(1)
        @Volatile var positionAtAdvanceMs = -1L
        /** MP-2d: every output volume the engine set (main thread), with when and how much PCM had been tapped by then. */
        val volumes = java.util.concurrent.CopyOnWriteArrayList<Triple<Long, Float, Int>>()
        /** MP-2e: the engine reported playing again after it had reported the end. */
        @Volatile var endedSeen = false
        @Volatile var endedAtMs = -1L
        @Volatile var playingAfterEnd = false
    }

    /** The engine exactly as PlaybackService builds it, with [resolver] installed as the session's resolver. */
    private fun play(resolver: io.github.segno_app.core.segno.MediaRequests, source: TrackSource, startMs: Long, next: TrackSource? = null): Run {
        val capture = Capture()
        lateinit var run: Run
        main {
            PlaybackDiagnostics.pcmTap = capture
            PlaybackDependencies.media = resolver
            val engine = PlaybackDependencies.newEngine(context)
            run = Run(capture, engine, CountDownLatch(1), CountDownLatch(1))
            engine.volumeApplied = { run.volumes += Triple(android.os.SystemClock.elapsedRealtime(), it, capture.frames) }
            engine.listener = AudioEngine.Listener {
                if (it is EngineEvent.State && it.isPlaying) { run.playing.countDown(); if (run.endedSeen) run.playingAfterEnd = true }
                if (it is EngineEvent.Failed) { run.failure = it.failure; run.ended.countDown() }
                if (it is EngineEvent.Ended) { if (!run.endedSeen) run.endedAtMs = android.os.SystemClock.elapsedRealtime(); run.endedSeen = true; run.ended.countDown() }
                if (it is EngineEvent.Advanced && run.advanced.count > 0) { run.positionAtAdvanceMs = engine.positionMs(); run.advanced.countDown() }
            }
            engine.load(EngineItem(OccurrenceId(), source, 0.0), next?.let { EngineItem(OccurrenceId(), it, 0.0) }, startMs, true)
        }
        return run
    }
    private val installed = PlaybackDependencies.media
    private fun Run.release() = main { engine.release(); PlaybackDiagnostics.pcmTap = null; PlaybackDependencies.media = installed }
    private fun Run.positionMs(): Long { var p = 0L; main { p = engine.positionMs() }; return p }
    private fun Run.awaitFrames(frames: Int) {
        repeat(750) { if (capture.frames >= frames || failure != null) return; Thread.sleep(20) }
    }
    /** MP-3b: until the engine has set [level] after the first [after] volume changes (a fade's end state); 3 s at most. */
    private fun Run.awaitVolume(level: Float, after: Int) {
        repeat(300) { if (volumes.drop(after).lastOrNull()?.second == level || failure != null) return; Thread.sleep(10) }
    }

    /** Where [len] left-channel frames of [pcm] from [from] match [ref] best, within 200 ms of [around], and that score. */
    private fun matchAt(pcm: ShortArray, from: Int, ref: ShortArray, len: Int, around: Int): Pair<Int, Double> {
        var best = -1; var bestScore = -2.0
        for (p in (around - 9_600).coerceAtLeast(0)..minOf(around + 9_600, ref.size / 2 - len)) {
            var dot = 0.0; var x2 = 0.0; var y2 = 0.0
            for (i in 0 until len) {
                val x = pcm[(from + i) * 2].toDouble(); val y = ref[(p + i) * 2].toDouble()
                dot += x * y; x2 += x * x; y2 += y * y
            }
            val score = dot / sqrt(x2 * y2)
            if (score > bestScore) { bestScore = score; best = p }
        }
        return best to bestScore
    }

    private fun status(line: String) = instrumentation.sendStatus(2, android.os.Bundle().apply { putString("stream", "MP-2c: $line\n") })

    /** The whole transcode as a local file, from [startMs] (exact GP-2 seek), for [frames] frames (or to its end). */
    private fun reference(startMs: Long, frames: Int = Int.MAX_VALUE): ShortArray {
        val file = File(context.cacheDir, "mp2c-full.opus").apply { writeBytes(asset("full.opus")) }
        val run = play(io.github.segno_app.core.testing.UrlMedia { error("file only") }, TrackSource.CachedFile(file.path), startMs)
        return try {
            if (frames == Int.MAX_VALUE) assertTrue("reference did not end", run.ended.await(40, TimeUnit.SECONDS))
            else run.awaitFrames(frames)
            run.capture.pcm()
        } finally { run.release(); file.delete() }
    }

    /** [throttled]: the transcode arrives at about 1.6x real time, so a seek 8 s ahead is past what is loaded. */
    private fun server(throttled: Boolean) = FakeSegnoServer().apply {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        streamOverrides = mapOf("mp2b" to (asset("full.opus") to "audio/ogg"), "mp2bnext" to (asset("full.opus") to "audio/ogg"))
        chunkedOverrides = setOf("mp2b", "mp2bnext")
        // Segno starts the transcode at the exact ms (tools/mp-2b/generate.sh).
        offsetStreams = mapOf(("mp2b" to TARGET_MS) to asset("from$TARGET_MS.opus"))
        if (throttled) streamThrottleBytes = 4_000
    }

    /** Plays for [playedFrames], pauses, seeks to [targets] (a burst when several), plays on; the mark and the requests it caused. */
    private fun Run.seekWhilePaused(server: FakeSegnoServer, playedFrames: Int, vararg targets: Long): Pair<Int, List<FakeSegnoServer.StreamRequest>> {
        assertTrue("playback did not start", playing.await(30, TimeUnit.SECONDS))
        awaitFrames(playedFrames)
        main { engine.pause() }
        Thread.sleep(500)
        val before = server.streamRequests.size
        val mark = capture.frames
        var ahead = -1L
        main { ahead = engine.details()?.bufferedAheadMs ?: -1 }
        status("seek from ${positionMs()} ms with $ahead ms buffered ahead")
        for ((i, target) in targets.withIndex()) {
            main { engine.seekTo(target) }
            if (i < targets.lastIndex) Thread.sleep(40)
        }
        val shown = positionMs()
        assertTrue("the position shows the target at once: $shown ms", shown in targets.last() - 100..targets.last() + 300)
        // Past the reopen debounce, still paused: what the tap gets after the mark is the seek's audio only.
        Thread.sleep(TranscodeSeek.REOPEN_DEBOUNCE_MS + 300)
        main { engine.play() }
        awaitFrames(mark + 4_096)
        assertNull(failure)
        return mark to server.streamRequests.drop(before).filter { it.id == "mp2b" }
    }

    /**
     * §6.1: Segno's `offsetMs` is audible time (the transcode is cut at that sample, Segno `opus.go`; the fixtures with
     * `ffmpeg -ss`), while a GP-2 seek in an Opus file (the reference here) works in Ogg granule time, which counts the
     * pre-skip: it lands [preSkip] frames (6.5 ms) earlier in the audio. So an offset stream starts [preSkip] frames after
     * the reference's target frame and plays no extra pre-skip frames at its end.
     */
    private fun Run.preSkip(): Int { var p = -1; main { p = engine.details()?.opusPreSkipFrames ?: -1 }; return p }

    private fun assertLandsOn(run: Run, ref: ShortArray, mark: Int, targetMs: Long, label: String, offsetStream: Boolean = false) {
        val expected = ((targetMs - 8_000) * 48).toInt() + if (offsetStream) run.preSkip() else 0
        // MP-3b: read before the match, which can take over a second on a busy emulator while the position runs on.
        val position = run.positionMs()
        val (lag, score) = matchAt(run.capture.pcm(), mark, ref, 4_096, expected)
        status("$label: lag ${lag - expected} frames (score ${"%.4f".format(score)})")
        assertTrue("$label matched at reference frame $lag (expected $expected, score $score)", score > 0.95 && lag == expected)
        assertTrue("engine position $position ms after the seek", position in targetMs - 100..targetMs + 1_500)
    }

    @Test(timeout = 150_000) fun aSeekPastTheBufferReopensAtTheTargetsSecond() {
        val ref = reference(8_000, 96_000)
        server(throttled = true).use { server ->
            val run = play(resolver(server), TrackSource.Remote("mp2b", StreamFormat.OPUS_128), 0)
            try {
                val (mark, requests) = run.seekWhilePaused(server, 24_000, TARGET_MS)
                assertEquals("one request at the target in ms: $requests", listOf("$TARGET_MS"), requests.map { it.offsetMs })
                assertLandsOn(run, ref, mark, TARGET_MS, "reopen seek to $TARGET_MS ms", offsetStream = true)
            } finally { run.release() }
        }
    }

    /** The seeked offset stream ends sample-exactly into the next transcode, which loads without an offset. */
    @Test(timeout = 180_000) fun aSeekedOffsetStreamEndsGaplesslyIntoTheNextTrack() {
        val whole = reference(0)
        val nextFrames = whole.size / 2
        server(throttled = true).use { server ->
            val run = play(resolver(server), TrackSource.Remote("mp2b", StreamFormat.OPUS_128), 0,
                next = TrackSource.Remote("mp2bnext", StreamFormat.OPUS_128))
            try {
                val (mark, requests) = run.seekWhilePaused(server, 24_000, TARGET_MS)
                assertEquals(listOf("$TARGET_MS"), requests.map { it.offsetMs })
                server.streamThrottleBytes = 0
                assertTrue("did not end", run.ended.await(60, TimeUnit.SECONDS))
                assertNull(run.failure)
                var preSkip = -1
                main { preSkip = run.engine.details()?.opusPreSkipFrames ?: -1 }
                assertTrue("pre-skip $preSkip", preSkip > 0)
                val first = (16_000 - TARGET_MS).toInt() * 48 // Audible time to the end, no pre-skip frames (see preSkip())
                val pcm = run.capture.pcm()
                val played = pcm.size / 2 - mark
                status("gapless after a seek: $first + $nextFrames frames expected, $played played")
                assertEquals("offset stream from the seek to its end, then the whole next track", first + nextFrames, played)
                val (lag, score) = matchAt(pcm, mark + first + 2_000, whole, 4_096, 2_000)
                status("gapless after a seek: next lag ${lag - 2_000} (score ${"%.4f".format(score)})")
                assertTrue("next track at reference frame $lag (score $score)", score > 0.99 && lag == 2_000)
                assertTrue("the next item is asked without an offset",
                    server.streamRequests.filter { it.id == "mp2bnext" }.all { it.offsetMs == null })
            } finally { run.release() }
        }
    }

    /**
     * A reopen still pending when the track auto-advances is dropped, and its target never reads as the new
     * track's position.
     */
    @Test(timeout = 240_000) fun aReopenPendingAtTheTrackEndDoesNotLeakIntoTheNextTrack() {
        // The seek must still be pending (debounced) on the old track when it ends: the lead before the end is tried
        // until one attempt lands in that window.
        for (leadMs in END_LEADS_MS) {
            server(throttled = false).use { server ->
                val run = play(resolver(server), TrackSource.Remote("mp2b", StreamFormat.OPUS_128), 0,
                    next = TrackSource.Remote("mp2bnext", StreamFormat.OPUS_128))
                try {
                    assertTrue("playback did not start", run.playing.await(30, TimeUnit.SECONDS))
                    val before = run.awaitPosition(16_000 - leadMs, run.advanced)
                    var seekAt = 0L; var shown = 0L; var from = 0L
                    // Backwards (nothing buffered there), so a reopen waits.
                    main { from = run.engine.positionMs(); run.engine.seekTo(4_000); shown = run.engine.positionMs(); seekAt = android.os.SystemClock.elapsedRealtime() }
                    assertTrue("did not advance", run.advanced.await(20, TimeUnit.SECONDS))
                    val waited = android.os.SystemClock.elapsedRealtime() - seekAt
                    status("lead $leadMs ms: advanced $waited ms after the seek at $from ms (shown $shown ms); position then ${run.positionAtAdvanceMs} ms")
                    // Inconclusive: the seek already landed on the next item, or the reopen ran before the end.
                    if (!before || shown != 4_000L || waited < 5 || waited >= TranscodeSeek.REOPEN_DEBOUNCE_MS) return@use
                    assertTrue("the next track reads the old seek's target: ${run.positionAtAdvanceMs} ms", run.positionAtAdvanceMs < 1_500)
                    Thread.sleep(TranscodeSeek.REOPEN_DEBOUNCE_MS + 300)
                    assertTrue("the next track plays on from its start: ${run.positionMs()} ms", run.positionMs() < 2_500)
                    assertTrue("the dropped reopen sent no request", server.streamRequests.none { it.offsetMs != null })
                    assertNull(run.failure)
                    return
                } finally { run.release() }
            }
        }
        fail("no attempt left the seek pending at the track's end")
    }

    /**
     * MP-2e: a backward seek just before the final track ends leaves a reopen pending; the end drops it. The
     * engine must not prepare the song again after "Finished", and the output level is back to normal.
     */
    @Test(timeout = 240_000) fun aReopenPendingAtTheFinalTrackEndDoesNotRestartIt() {
        for (leadMs in END_LEADS_MS) {
            server(throttled = false).use { server ->
                val run = play(resolver(server), TrackSource.Remote("mp2b", StreamFormat.OPUS_128), 0)
                try {
                    assertTrue("playback did not start", run.playing.await(30, TimeUnit.SECONDS))
                    val before = run.awaitPosition(16_000 - leadMs, run.ended)
                    var seekAt = 0L; var shown = 0L; var from = 0L
                    main { from = run.engine.positionMs(); run.engine.seekTo(4_000); shown = run.engine.positionMs(); seekAt = android.os.SystemClock.elapsedRealtime() }
                    assertTrue("did not end", run.ended.await(20, TimeUnit.SECONDS))
                    val waited = run.endedAtMs - seekAt
                    status("final track, lead $leadMs ms: ended $waited ms after the seek at $from ms (shown $shown ms)")
                    // Inconclusive: the track had ended before the seek, or the reopen ran before the end.
                    if (!before || shown != 4_000L || waited < 0 || waited >= TranscodeSeek.REOPEN_DEBOUNCE_MS) return@use
                    Thread.sleep(TranscodeSeek.REOPEN_DEBOUNCE_MS + 1_000)
                    assertTrue("the dropped reopen sent a request: ${server.streamRequests}", server.streamRequests.none { it.offsetMs != null })
                    assertFalse("playing again after the end", run.playingAfterEnd)
                    assertEquals("the level is back: ${run.volumes}", 1f, run.volumes.last().second)
                    assertNull(run.failure)
                    return
                } finally { run.release() }
            }
        }
        fail("no attempt left the seek pending at the final track's end")
    }

    /**
     * MP-3b: polls the reported position up to [targetMs] and returns at once: true, or false when [end] came first
     * (30 s at most). The loop before this one did not stop at the target: it went on through the rest of its 6 000
     * main-thread round trips, which put off the seek by about 150 ms on one emulator and up to 950 ms on another;
     * there every lead seeked after the end (or the reopen ran first), and both pending-at-the-end tests were inconclusive.
     */
    private fun Run.awaitPosition(targetMs: Long, end: CountDownLatch): Boolean {
        repeat(6_000) {
            val read = positionMs() // On the main thread, after any end event already sent: then the latch is down.
            if (end.count == 0L) return false
            if (read >= targetMs) return true
            Thread.sleep(5)
        }
        return false
    }

    /** Seeks while playing (not paused, unlike [seekWhilePaused]); the time of the seek and the requests from it. */
    private fun Run.seekWhilePlaying(server: FakeSegnoServer, playedFrames: Int, target: Long): Pair<Long, List<FakeSegnoServer.StreamRequest>> {
        assertTrue("playback did not start", playing.await(30, TimeUnit.SECONDS))
        awaitFrames(playedFrames)
        val before = server.streamRequests.size
        var at = 0L
        main { at = android.os.SystemClock.elapsedRealtime(); engine.seekTo(target) }
        Thread.sleep(TranscodeSeek.REOPEN_DEBOUNCE_MS + 1_500)
        assertNull(failure)
        return at to server.streamRequests.drop(before).filter { it.id == "mp2b" }
    }

    /**
     * MP-2d: during a reopen seek the old audio is faded out within 30 ms and held silent until the new stream has
     * replaced it; then the exact previous level comes back and the new audio starts 0 frames off the target.
     * The tap sees the PCM before the output volume, so the silence is checked on the volume the engine sets.
     */
    @Test(timeout = 150_000) fun mp2dAReopenSeekSilencesTheOldAudioUntilTheNewPosition() {
        val ref = reference(8_000, 96_000)
        server(throttled = true).use { server ->
            val run = play(resolver(server), TrackSource.Remote("mp2b", StreamFormat.OPUS_128), 0)
            try {
                val (seekAt, requests) = run.seekWhilePlaying(server, 24_000, TARGET_MS)
                assertEquals("a reopen: $requests", listOf("$TARGET_MS"), requests.map { it.offsetMs })
                val changes = run.volumes.toList()
                status("MP-2d volumes: " + changes.joinToString { "+${it.first - seekAt} ms ${it.second}" })
                val silentAt = changes.indexOfFirst { it.second == 0f }
                assertTrue("never silent: $changes", silentAt > 0)
                assertTrue("fades from the seek on", changes.first().first - seekAt <= 5 && changes.first().second < 1f)
                assertEquals("a falling ramp", changes.take(silentAt + 1).map { it.second }.sortedDescending(), changes.take(silentAt + 1).map { it.second })
                val fadeMs = changes[silentAt].first - seekAt
                // 30 ms by design (SeekSilence.RAMP_MS); main-thread scheduling on an emulator adds a little.
                assertTrue("silent after $fadeMs ms", fadeMs <= SeekSilence.RAMP_MS + 20)
                // MP-3c: held, then the seek fade-in (once the new stream plays) to exactly the previous level.
                run.awaitVolume(1f, after = silentAt + 1)
                val rise = run.volumes.toList().drop(silentAt + 1).filter { it.second > 0f }
                assertEquals("held, then a rising fade to exactly 1: $rise", rise.map { it.second }.sorted(), rise.map { it.second })
                assertTrue("a fade, not a jump: $rise", rise.size >= 3 && rise.last().second == 1f)
                val restoredMs = rise.first().first - seekAt
                assertTrue("restored with the reopen ($restoredMs ms), not before", restoredMs >= TranscodeSeek.REOPEN_DEBOUNCE_MS - 5)
                // The new stream's audio follows the last flush, at the target's frame exactly.
                run.awaitFrames(run.capture.frames + 8_192)
                val start = run.capture.flushedAt.last()
                assertTrue("the flush that dropped the old audio came with the reopen", start >= changes[silentAt].third)
                val expected = ((TARGET_MS - 8_000) * 48).toInt() + run.preSkip() // a reopen: an offset stream (see preSkip())
                val (lag, score) = matchAt(run.capture.pcm(), start, ref, 4_096, expected)
                status("MP-2d: silent after $fadeMs ms, restored after $restoredMs ms; new audio lag ${lag - expected} frames (score ${"%.4f".format(score)})")
                assertTrue("new audio at reference frame $lag (expected $expected, score $score)", score > 0.95 && lag == expected)
            } finally { run.release() }
        }
    }

    /**
     * MP-3c: a seek while playing, to [target]: one fade out within 30 ms, the seek once silent (the flush after the
     * silence), held, then one short fade-in to exactly 1; the new audio starts 0 frames off [target] in [ref] (the song
     * from 8 s). The tap is before the output volume, as in MP-2d.
     */
    private fun Run.assertSeekFades(ref: ShortArray, label: String, target: Long) {
        val before = volumes.size
        val flushes = capture.flushedAt.size
        var at = 0L
        main { at = android.os.SystemClock.elapsedRealtime(); engine.seekTo(target) }
        val shown = positionMs()
        assertTrue("$label: the position shows the target at once: $shown ms", shown in target - 100..target + 300)
        awaitVolume(1f, after = before)
        Thread.sleep(300) // a later step would show up here
        assertNull(failure)
        val changes = volumes.drop(before)
        status("MP-3c $label volumes: " + changes.joinToString { "+${it.first - at} ms ${"%.3f".format(it.second)}" })
        val silentAt = changes.indexOfFirst { it.second == 0f }
        assertTrue("$label: never silent: $changes", silentAt > 0)
        val down = changes.take(silentAt + 1).map { it.second }; val up = changes.drop(silentAt).map { it.second }
        assertEquals("$label: one falling ramp", down.sortedDescending(), down)
        assertEquals("$label: then one rising ramp (no stutter)", up.sorted(), up)
        assertTrue("$label: a fade-in, not a jump: $up", up.count { it > 0f } >= 3 && up.last() == 1f)
        val fadeMs = changes[silentAt].first - at
        assertTrue("$label: silent after $fadeMs ms", fadeMs <= SeekSilence.RAMP_MS + 20)
        val newFlushes = capture.flushedAt.drop(flushes).distinct() // a seek flushes the processors twice, at one frame
        assertEquals("$label: one seek: $newFlushes", 1, newFlushes.size)
        assertTrue("$label: the seek's flush came once silent", newFlushes.single() >= changes[silentAt].third)
        val start = newFlushes.single()
        awaitFrames(start + 8_192)
        val expected = ((target - 8_000) * 48).toInt()
        val (lag, score) = matchAt(capture.pcm(), start, ref, 4_096, expected)
        val inMs = changes.last().first - changes.drop(silentAt).first { it.second > 0f }.first
        status("MP-3c $label: silent after $fadeMs ms, fade-in over $inMs ms; new audio lag ${lag - expected} frames (score ${"%.4f".format(score)})")
        assertTrue("$label: new audio at reference frame $lag (expected $expected, score $score)", score > 0.95 && lag == expected)
        assertTrue("$label: plays on past the target: ${positionMs()} ms", positionMs() > target)
    }

    /** MP-3c: a song on the phone (cached or kept file) fades on a seek, and lands sample-exact. */
    @Test(timeout = 150_000) fun mp3cASeekInALocalFileFadesAndLandsExactly() {
        val ref = reference(8_000, 96_000)
        playLocal(24_000) { run -> run.assertSeekFades(ref, "local file", TARGET_MS) }
    }

    /** MP-3: the MP-2b chirp from a local file (no server), playing for [playedFrames] frames. */
    private fun playLocal(playedFrames: Int, block: (Run) -> Unit) {
        val file = File(context.cacheDir, "mp3-full.opus").apply { writeBytes(asset("full.opus")) }
        val run = play(io.github.segno_app.core.testing.UrlMedia { error("file only") }, TrackSource.CachedFile(file.path), 0)
        try {
            assertTrue("playback did not start", run.playing.await(30, TimeUnit.SECONDS))
            run.awaitFrames(playedFrames)
            assertNull(run.failure)
            block(run)
        } finally { run.release(); file.delete() }
    }
    private fun Run.pauseAndSettle(): Triple<Long, Long, Long> {
        var at = 0L; var from = 0L
        main { at = android.os.SystemClock.elapsedRealtime(); from = engine.positionMs(); engine.pause() }
        Thread.sleep(600)
        val stopped = positionMs()
        Thread.sleep(300)
        assertEquals("paused: the position stands", stopped, positionMs())
        return Triple(at, from, stopped)
    }

    /**
     * MP-3: a pause is a ~150 ms ramp down of the output volume, not a cut; the audio plays on meanwhile, so the paused
     * position is where the fade ended; then the exact previous level comes back (while paused). As in MP-2d, the PCM
     * tap is before the output volume, so the captured output is the volume the engine sets and its timing.
     */
    @Test(timeout = 120_000) fun mp3PauseFadesOutOverAboutAHundredFiftyMilliseconds() = playLocal(24_000) { run ->
        val (at, from, stopped) = run.pauseAndSettle()
        val changes = run.volumes.toList()
        status("MP-3 pause volumes: " + changes.joinToString { "+${it.first - at} ms ${"%.3f".format(it.second)}" })
        val silentAt = changes.indexOfFirst { it.second == 0f }
        assertTrue("never silent: $changes", silentAt >= 9)
        val ramp = changes.take(silentAt + 1).map { it.second }
        assertEquals("a falling ramp, not a cut", ramp.sortedDescending(), ramp)
        assertTrue("first step small: $ramp", ramp.first() > 0.8f)
        val fadeMs = changes[silentAt].first - at
        assertTrue("faded over $fadeMs ms", fadeMs in SeekSilence.FADE_MS - 15..SeekSilence.FADE_MS + 60)
        assertEquals("then exactly the previous level, once", listOf(1f), changes.drop(silentAt + 1).map { it.second })
        val ran = stopped - from
        status("MP-3: silent after $fadeMs ms; the position ran on $ran ms after pause()")
        assertTrue("the audio played on through the fade: $ran ms", ran in 100L..400L)
    }

    private companion object {
        const val TARGET_MS = 8_500L
        /** MP-3b: leads for the pending-at-the-end tests, inside the 200 ms debounce (the seek now lands on time). */
        val END_LEADS_MS = listOf(100L, 150L, 60L, 120L)
    }
}
