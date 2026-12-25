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
 * MP-2b (§6.1): a load (takeover, cold-start resume) onto an uncached, unseekable Opus transcode continues at the
 * handed-off position: the stream is asked with Segno's `offsetMs` at that position (§6.1), and the audio, the engine's
 * position and the end cap (`offsetMs × 48` more) are in song time. Fixtures: tools/mp-2b/generate.sh (a 16 s chirp as an
 * Opus 128 transcode from 0 and from each offset the tests ask).
 */
@UnstableApi
class Mp2bOffsetResumeDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private fun asset(name: String) = instrumentation.context.assets.open("mp2b/$name").use { it.readBytes() }

    private class Capture : TeeAudioProcessor.AudioBufferSink {
        val bytes = ByteArrayOutputStream()
        @Volatile var frames = 0
        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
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
        @Volatile var durationMs: Long? = null
    }

    /**
     * Plays through the engine exactly as PlaybackService builds it ([PlaybackDependencies.newEngine]), with [resolver]
     * installed as the session's resolver (the shipping wiring must forward the offset capability).
     */
    private fun play(resolver: io.github.segno_app.core.segno.MediaRequests, source: TrackSource, startMs: Long, next: TrackSource? = null): Run {
        val capture = Capture()
        lateinit var run: Run
        main {
            PlaybackDiagnostics.pcmTap = capture
            PlaybackDependencies.media = resolver
            val engine = PlaybackDependencies.newEngine(context)
            run = Run(capture, engine, CountDownLatch(1), CountDownLatch(1))
            engine.listener = AudioEngine.Listener {
                if (it is EngineEvent.State) { it.durationMs?.let { d -> run.durationMs = d }; if (it.isPlaying) run.playing.countDown() }
                if (it is EngineEvent.Failed) { run.failure = it.failure; run.ended.countDown() }
                if (it is EngineEvent.Ended) run.ended.countDown()
            }
            engine.load(EngineItem(OccurrenceId(), source, 0.0), next?.let { EngineItem(OccurrenceId(), it, 0.0) }, startMs, true)
        }
        return run
    }
    private val installed = PlaybackDependencies.media
    private fun Run.release() = main { engine.release(); PlaybackDiagnostics.pcmTap = null; PlaybackDependencies.media = installed }
    /**
     * §6.1: Segno's `offsetMs` is audible time (the transcode is cut at that sample, Segno `opus.go`; the fixtures with
     * `ffmpeg -ss`), while a GP-2 seek in an Opus file (the reference here) works in Ogg granule time, which counts the
     * pre-skip: it lands [preSkip] frames (6.5 ms) earlier in the audio. So an offset stream starts [preSkip] frames after
     * the reference's target frame and plays no extra pre-skip frames at its end.
     */
    private fun Run.preSkip(): Int { var p = -1; main { p = engine.details()?.opusPreSkipFrames ?: -1 }; return p }

    private fun Run.positionMs(): Long { var p = 0L; main { p = engine.positionMs() }; return p }
    private fun Run.awaitFrames(frames: Int) {
        repeat(750) { if (capture.frames >= frames || failure != null) return; Thread.sleep(20) }
    }

    /** Lag in [ref] frames (within 200 ms of [around]) where [len] left-channel frames of [pcm] match best, and that score. */
    private fun bestMatch(pcm: ShortArray, ref: ShortArray, len: Int, around: Int): Pair<Int, Double> {
        var best = -1; var bestScore = -2.0
        for (p in (around - 9_600).coerceAtLeast(0)..minOf(around + 9_600, ref.size / 2 - len)) {
            var dot = 0.0; var x2 = 0.0; var y2 = 0.0
            for (i in 0 until len) {
                val x = pcm[i * 2].toDouble(); val y = ref[(p + i) * 2].toDouble()
                dot += x * y; x2 += x * x; y2 += y * y
            }
            val score = dot / sqrt(x2 * y2)
            if (score > bestScore) { bestScore = score; best = p }
        }
        return best to bestScore
    }

    /** Where [len] left-channel frames of [pcm] from [from] match [ref] best, within 200 ms of [around], and that score. */
    private fun matchAt(pcm: ShortArray, from: Int, ref: ShortArray, len: Int, around: Int) =
        bestMatch(pcm.copyOfRange(from * 2, (from + len) * 2), ref, len, around)

    private fun status(line: String) = instrumentation.sendStatus(2, android.os.Bundle().apply { putString("stream", "MP-2b: $line\n") })

    /** The whole transcode as a local file, from [startMs] (exact GP-2 seek), for [frames] frames (or to its end). */
    private fun reference(startMs: Long, frames: Int = Int.MAX_VALUE): ShortArray {
        val file = File(context.cacheDir, "mp2b-full.opus").apply { writeBytes(asset("full.opus")) }
        val run = play(io.github.segno_app.core.testing.UrlMedia { error("file only") }, TrackSource.CachedFile(file.path), startMs)
        return try {
            if (frames == Int.MAX_VALUE) assertTrue("reference did not end", run.ended.await(40, TimeUnit.SECONDS))
            else run.awaitFrames(frames)
            run.capture.pcm()
        } finally { run.release(); file.delete() }
    }

    private fun server() = FakeSegnoServer().apply {
        java.util.logging.Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = java.util.logging.Level.OFF
        streamOverrides = mapOf("mp2b" to (asset("full.opus") to "audio/ogg"), "mp2bnext" to (asset("full.opus") to "audio/ogg"))
        chunkedOverrides = setOf("mp2b", "mp2bnext") // a fresh transcode: chunked, no length, Range ignored
        // Segno starts the transcode at the exact ms (tools/mp-2b/generate.sh encodes each one from the source).
        offsetStreams = listOf(HANDOFF_MS, SEEK_MS, RESUME_MS).associate { ("mp2b" to it) to asset("from$it.opus") }
    }

    @Test(timeout = 120_000) fun aLoadOntoAnUnseekableTranscodeContinuesAtTheHandedOffPositionToAnExactEnd() {
        // Reference: the whole transcode as a local file, seeked exactly (GP-2) to 8.0 s.
        val ref = reference(8_000, 96_000)
        assertTrue("reference decoded ${ref.size / 2} frames", ref.size / 2 >= 96_000)

        server().use { server ->
            val run = play(resolver(server), TrackSource.Remote("mp2b", StreamFormat.OPUS_128), HANDOFF_MS)
            try {
                assertTrue("playback did not start", run.playing.await(30, TimeUnit.SECONDS))
                val requests = server.streamRequests.filter { it.id == "mp2b" }
                assertEquals("asked at the handed-off position in ms: $requests", listOf("$HANDOFF_MS"), requests.map { it.offsetMs }.distinct())
                run.awaitFrames(4_096)
                val position = run.positionMs()
                assertTrue("engine position $position ms right after the start", position in HANDOFF_MS - 100..HANDOFF_MS + 1_500)
                // The first audible frame is the song's frame at 8.5 s: 0.5 s after the reference's 8.0 s (plus its pre-skip).
                val expected = ((HANDOFF_MS - 8_000) * 48).toInt() + run.preSkip()
                val (lag, score) = bestMatch(run.capture.pcm(), ref, 4_096, expected)
                instrumentation.sendStatus(2, android.os.Bundle().apply { putString("stream",
                    "MP-2b: start lag ${lag - expected} frames (score ${"%.4f".format(score)}), engine $position ms after ${run.capture.frames} frames\n") })
                assertTrue("start matched at reference frame $lag (expected $expected, score $score)", score > 0.95 && kotlin.math.abs(lag - expected) <= 48)
                var preSkip = -1
                main { preSkip = run.engine.details()?.opusPreSkipFrames ?: -1 }
                assertTrue("pre-skip $preSkip", preSkip > 0)
                assertTrue("did not end", run.ended.await(30, TimeUnit.SECONDS))
                assertNull(run.failure)
                // End cap in song frames: the offset stream's last granule + offsetMs × 48; nothing cut, nothing extra.
                assertEquals("frames from the handed-off position to the end", (16_000 - HANDOFF_MS).toInt() * 48, run.capture.frames)
            } finally { run.release() }
        }
    }

    /** The gapless boundary after an offset stream is sample-exact; the next item loads without an offset. */
    @Test(timeout = 180_000) fun anOffsetStreamEndsGaplesslyIntoTheNextTrack() {
        val whole = reference(0)
        val nextFrames = whole.size / 2
        server().use { server ->
            val run = play(resolver(server), TrackSource.Remote("mp2b", StreamFormat.OPUS_128), HANDOFF_MS,
                next = TrackSource.Remote("mp2bnext", StreamFormat.OPUS_128))
            try {
                assertTrue("playback did not start", run.playing.await(30, TimeUnit.SECONDS))
                assertTrue("did not end", run.ended.await(60, TimeUnit.SECONDS))
                assertNull(run.failure)
                var preSkip = -1
                main { preSkip = run.engine.details()?.opusPreSkipFrames ?: -1 }
                assertTrue("pre-skip $preSkip", preSkip > 0)
                val first = (16_000 - HANDOFF_MS).toInt() * 48 // audible time to the end, no pre-skip frames (see preSkip())
                val pcm = run.capture.pcm()
                status("gapless after offset: $first + $nextFrames frames expected, ${pcm.size / 2} played, " +
                    "requests ${server.streamRequests.map { it.id to it.offsetMs }}")
                assertEquals("offset stream to its end, then the whole next track", first + nextFrames, pcm.size / 2)
                // Just after the boundary: the next track's own frame 2000 at frame first + 2000 (none missing, none extra).
                val (lag, score) = matchAt(pcm, first + 2_000, whole, 4_096, 2_000)
                // Just before it: the song's last frames (the offset stream is a separate encode: matched, not equal).
                val (tail, tailScore) = matchAt(pcm, first - 6_000, whole, 4_096, nextFrames - 6_000)
                status("gapless after offset: next lag ${lag - 2_000} (score ${"%.4f".format(score)}), " +
                    "tail lag ${tail - (nextFrames - 6_000)} (score ${"%.4f".format(tailScore)}), next requests " +
                    server.streamRequests.filter { it.id == "mp2bnext" }.map { it.offsetMs })
                assertTrue("next track at reference frame $lag (score $score)", score > 0.99 && lag == 2_000)
                assertTrue("song tail at reference frame $tail (score $tailScore)", tailScore > 0.95 && kotlin.math.abs(tail - (nextFrames - 6_000)) <= 1)
                assertTrue("the next item is asked without an offset",
                    server.streamRequests.filter { it.id == "mp2bnext" }.all { it.offsetMs == null })
            } finally { run.release() }
        }
    }

    /**
     * A resume less than 80 ms past a whole second, loaded into an engine that just played an Opus item (its
     * Opus decoder may be flushed and reused rather than created), still starts on the handed-off frame.
     */
    @Test(timeout = 150_000) fun aResumeJustPastAWholeSecondIntoAUsedOpusDecoderStartsOnTime() {
        val ref = reference(8_000, 96_000)
        server().use { server ->
            val run = play(resolver(server), TrackSource.Remote("mp2bnext", StreamFormat.OPUS_128), 0)
            try {
                assertTrue("first item did not start", run.playing.await(30, TimeUnit.SECONDS))
                run.awaitFrames(48_000)
                // Paused, nothing reaches the tap (bound when the engine was built): what follows is the new item.
                main { run.engine.pause() }
                Thread.sleep(500)
                val mark = run.capture.frames
                main { run.engine.load(EngineItem(OccurrenceId(), TrackSource.Remote("mp2b", StreamFormat.OPUS_128), 0.0), null, RESUME_MS, true) }
                run.awaitFrames(mark + 4_096)
                assertNull(run.failure)
                assertEquals(listOf("$RESUME_MS"), server.streamRequests.filter { it.id == "mp2b" }.map { it.offsetMs }.distinct())
                val expected = ((RESUME_MS - 8_000) * 48).toInt() + run.preSkip()
                val (lag, score) = matchAt(run.capture.pcm(), mark, ref, 4_096, expected)
                status("resume at $RESUME_MS ms into a used engine: start lag ${lag - expected} frames (score ${"%.4f".format(score)})")
                assertTrue("start matched at reference frame $lag (expected $expected, score $score)", score > 0.95 && kotlin.math.abs(lag - expected) <= 48)
            } finally { run.release() }
        }
    }

    /** A seek after the offset opens the item again at the target (`offsetMs`, exact ms) and lands on it. */
    @Test(timeout = 150_000) fun aSeekAfterTheOffsetLandsOnTheTargetInSongTime() {
        val ref = reference(8_000, 96_000)
        server().use { server ->
            val run = play(resolver(server), TrackSource.Remote("mp2b", StreamFormat.OPUS_128), HANDOFF_MS)
            try {
                assertTrue("playback did not start", run.playing.await(30, TimeUnit.SECONDS))
                run.awaitFrames(4_096)
                main { run.engine.pause() }
                Thread.sleep(500)
                val before = server.streamRequests.size
                val mark = run.capture.frames
                main { run.engine.seekTo(SEEK_MS) }
                Thread.sleep(TranscodeSeek.REOPEN_DEBOUNCE_MS + 300) // MP-2c: reopens are debounced; still paused meanwhile
                main { run.engine.play() }
                run.awaitFrames(mark + 4_096)
                assertNull(run.failure)
                val after = server.streamRequests.drop(before).filter { it.id == "mp2b" }
                assertTrue("reopened at the target in ms: $after", after.isNotEmpty() && after.all { it.offsetMs == "$SEEK_MS" })
                val position = run.positionMs()
                assertTrue("engine position $position ms after the seek", position in SEEK_MS - 100..SEEK_MS + 1_500)
                val expected = ((SEEK_MS - 8_000) * 48).toInt() + run.preSkip()
                val (lag, score) = matchAt(run.capture.pcm(), mark, ref, 4_096, expected)
                status("seek to $SEEK_MS ms on the offset stream: lag ${lag - expected} frames (score ${"%.4f".format(score)})")
                assertTrue("seek matched at reference frame $lag (expected $expected, score $score)", score > 0.95 && kotlin.math.abs(lag - expected) <= 48)
            } finally { run.release() }
        }
    }

    private companion object { const val SEEK_MS = 8_900L; const val HANDOFF_MS = 8_500L; const val RESUME_MS = 8_030L }
}
