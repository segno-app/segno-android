package io.github.segno_app.android

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.*
import io.github.segno_app.core.playback.*
import io.github.segno_app.core.testing.SyntheticLibrary
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

@UnstableApi
class Fx6PlaybackDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
    private class Capture : TeeAudioProcessor.AudioBufferSink {
        val bytes = ByteArrayOutputStream()
        @Volatile var frames = 0
        @Volatile var rate = 0
        @Volatile var reset = false
        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            assertEquals(2, channelCount); assertEquals(C.ENCODING_PCM_16BIT, encoding)
            rate = sampleRateHz
            if (reset) { bytes.reset(); frames = 0; reset = false }
        }
        override fun handleBuffer(buffer: ByteBuffer) {
            val chunk = ByteArray(buffer.remaining()); buffer.get(chunk); bytes.write(chunk)
            frames += chunk.size / 4
        }
    }
    private fun eventually(check: () -> Boolean) {
        repeat(500) { if (check()) return; Thread.sleep(20) }
        fail("Playback condition timed out")
    }

    /** Best normalised-correlation position of [len] left-channel frames of [pcm] from [from] in [ref], plus the best score at |lag| > 8 from it. */
    private fun bestMatch(pcm: ShortArray, from: Int, ref: ShortArray, len: Int): Triple<Int, Double, Double> {
        val scores = DoubleArray(ref.size / 2 - len + 1)
        for (p in scores.indices) {
            var dot = 0.0; var x2 = 0.0; var y2 = 0.0
            for (i in 0 until len) {
                val x = pcm[(from + i) * 2].toDouble(); val y = ref[(p + i) * 2].toDouble()
                dot += x * y; x2 += x * x; y2 += y * y
            }
            scores[p] = dot / sqrt(x2 * y2)
        }
        val best = scores.indices.maxByOrNull { scores[it] }!!
        val second = scores.indices.filter { kotlin.math.abs(it - best) > 8 }.maxOfOrNull { scores[it] } ?: -1.0
        return Triple(best, scores[best], second)
    }

    /**
     * Codec seek points are not necessarily the requested position; locate the real audible start.
     * The start is found by matching 4096 captured frames from [skip] on and is returned as the audible frame
     * of the capture's first frame. GP-Q4: an Ogg seek that resolves through the seek map starts decoding at
     * the target packet without pre-roll, and a fresh decoder converges only within the first 80 ms (3840
     * frames), so the head is not matched with the 0.94 gate. Instead, when [skip] > 0 the head must still be
     * contiguous: 1024-frame windows at 0/1024/2048/3072 after the start must peak exactly at start + offset
     * (score >= 0.8; the cold head scored 0.88 to 0.99), so a packet added or dropped there fails.
     * The ~276-frame self-similar alias of the reference (score about 0.96) is rejected by requiring a margin
     * of 0.02 to the next peak.
     */
    private fun referenceStart(capture: Capture, asset: String, skip: Int = 0): Int {
        val reference = instrumentation.context.assets.open("gapless/$asset").use { it.readBytes() }
        val ref = ShortArray(reference.size / 2)
        ByteBuffer.wrap(reference).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(ref)
        val pcm = ShortArray(capture.bytes.size() / 2)
        ByteBuffer.wrap(capture.bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
        val window = 4096
        assertTrue(pcm.size >= (skip + window) * 2)
        val (best, score, second) = bestMatch(pcm, skip, ref, window)
        assertTrue("No matching PCM in $asset ($score)", score > .94)
        assertTrue("Ambiguous PCM match in $asset ($score vs $second)", score - second > .02)
        assertTrue("Capture starts before the reference ($best, $skip)", best >= skip)
        val start = best - skip
        for (offset in 0 until skip step 1024) {
            val (at, s, _) = bestMatch(pcm, offset, ref, 1024)
            assertTrue("Capture head not contiguous at +$offset: expected ${start + offset}, matched $at ($s)", at == start + offset && s >= .8)
        }
        return start
    }

    @Test(timeout = 90_000) fun opusTo96kFlacReplacementDropsOldTrimStateAndKeepsGain() {
        val opus = File(context.cacheDir, "fx6-source.opus").apply { writeBytes(SyntheticLibrary.albums.first().tracks.first().bytes("opus")) }
        val flac = File(context.cacheDir, "fx6-source.flac").apply {
            writeBytes(instrumentation.context.assets.open("gapless/fx6-96k.flac").use { it.readBytes() })
        }
        // Compare with the same real engine seeking directly into FLAC. The synthetic sine is
        // periodic, so correlation alone cannot identify its absolute seek position.
        val direct = Capture()
        val directEnded = CountDownLatch(1)
        var directEngine: ExoAudioEngine? = null
        try {
            main {
                PlaybackDiagnostics.pcmTap = direct
                directEngine = ExoAudioEngine(context, io.github.segno_app.core.testing.UrlMedia { error("File only") }).also { e ->
                    e.listener = AudioEngine.Listener {
                        if (it is EngineEvent.Ended || it is EngineEvent.Failed) directEnded.countDown()
                    }
                    e.load(EngineItem(OccurrenceId(), TrackSource.CachedFile(flac.path), -6.020599913279624), null, 2000, true)
                }
            }
            assertTrue(directEnded.await(20, TimeUnit.SECONDS))
            assertTrue(direct.frames > 90_000)
        } finally { main { directEngine?.release(); PlaybackDiagnostics.pcmTap = null } }
        val capture = Capture()
        val ended = CountDownLatch(1)
        var engine: ExoAudioEngine? = null
        var failure: PlaybackFailure? = null
        try {
            main {
                PlaybackDiagnostics.pcmTap = capture
                engine = ExoAudioEngine(context, io.github.segno_app.core.testing.UrlMedia { error("File only") }).also { e ->
                    e.listener = AudioEngine.Listener {
                        if (it is EngineEvent.Failed) { failure = it.failure; ended.countDown() }
                        if (it is EngineEvent.Ended) ended.countDown()
                    }
                    e.load(EngineItem(OccurrenceId(), TrackSource.CachedFile(opus.path), -6.020599913279624), null, 0, true)
                }
            }
            eventually { capture.frames > 4096 }
            main {
                assertNotNull("Regression requires the old Opus end cap", engine!!.details()!!.trimEndFrames)
                capture.reset = true
                engine!!.replaceCurrentSource(TrackSource.CachedFile(flac.path), 2000)
            }
            assertTrue(ended.await(20, TimeUnit.SECONDS)); assertNull(failure)
            assertEquals(96_000, capture.rate)
            assertEquals("Replacement must match a direct FLAC seek", direct.frames, capture.frames)
            assertArrayEquals(direct.bytes.toByteArray(), capture.bytes.toByteArray())
            val samples = ShortArray(capture.bytes.size() / 2)
            ByteBuffer.wrap(capture.bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
            assertTrue("Replacement must retain the occurrence gain", samples.maxOf { kotlin.math.abs(it.toInt()) } in 1300..1600)
            main {
                assertNull(engine!!.details()!!.opusPreSkipFrames)
                assertNull(engine!!.details()!!.trimEndFrames)
            }
        } finally {
            main { engine?.release(); PlaybackDiagnostics.pcmTap = null }
            opus.delete(); flac.delete()
        }
    }

    @Test(timeout = 120_000) fun opusSeeksBefore80msHaveAnExactEndCap() {
        val file = File(context.cacheDir, "fx6-early.opus").apply { writeBytes(SyntheticLibrary.albums.first().tracks.first().bytes("opus")) }
        try { for (beforePcm in listOf(false, true)) for (target in listOf(0L, 20L, 50L)) {
            val capture = Capture()
            val ended = CountDownLatch(1)
            var failure: PlaybackFailure? = null
            var engine: ExoAudioEngine? = null
            try {
                main {
                    PlaybackDiagnostics.pcmTap = capture
                    engine = ExoAudioEngine(context, io.github.segno_app.core.testing.UrlMedia { error("File only") }).also { e ->
                        e.listener = AudioEngine.Listener {
                            if (it is EngineEvent.Failed) { failure = it.failure; ended.countDown() }
                            if (it is EngineEvent.Ended) ended.countDown()
                        }
                        // Never a target: ExoPlayer ignores a seek to the position it still reports.
                        e.load(EngineItem(OccurrenceId(), TrackSource.CachedFile(file.path), 0.0), null, 1500, !beforePcm)
                        if (beforePcm) { e.seekTo(target); e.play() }
                    }
                }
                if (!beforePcm) {
                    eventually { capture.frames >= 4096 }
                    main { capture.reset = true; engine!!.seekTo(target) }
                }
                assertTrue(ended.await(20, TimeUnit.SECONDS)); assertNull(failure)
                File(context.getExternalFilesDir(null), "fx6-early-$target-$beforePcm.pcm")
                    .writeBytes(capture.bytes.toByteArray())
                // Past the decoder's convergence (Opus seek pre-roll, 3840 frames): see referenceStart.
                val best = try { referenceStart(capture, "fx6-opus-start.s16", skip = 4096) }
                    catch (e: AssertionError) { throw AssertionError("Early seek $target beforePcm=$beforePcm frames=${capture.frames}: ${e.message}", e) }
                assertEquals("Early seek $target beforePcm=$beforePcm end cap, audible start=$best", 100_003 - best, capture.frames)
            } finally { main { engine?.release(); PlaybackDiagnostics.pcmTap = null } }
        } } finally { file.delete() }
    }

    /** Plays [file] to its end with a 0 dB gain; [seekMs] during playback (after 4096 frames) or before the first PCM. */
    private fun playOpus(file: File, seekMs: Long?, beforePcm: Boolean): ByteArray {
        val capture = Capture()
        val ended = CountDownLatch(1)
        var failure: PlaybackFailure? = null
        var engine: ExoAudioEngine? = null
        try {
            main {
                PlaybackDiagnostics.pcmTap = capture
                engine = ExoAudioEngine(context, io.github.segno_app.core.testing.UrlMedia { error("File only") }).also { e ->
                    e.listener = AudioEngine.Listener {
                        if (it is EngineEvent.Failed) { failure = it.failure; ended.countDown() }
                        if (it is EngineEvent.Ended) ended.countDown()
                    }
                    if (seekMs == null) e.load(EngineItem(OccurrenceId(), TrackSource.CachedFile(file.path), 0.0), null, 0, true)
                    else {
                        // Never a target: ExoPlayer ignores a seek to the position it still reports.
                        e.load(EngineItem(OccurrenceId(), TrackSource.CachedFile(file.path), 0.0), null, 1500, !beforePcm)
                        if (beforePcm) { e.seekTo(seekMs); e.play() }
                    }
                }
            }
            if (seekMs != null && !beforePcm) {
                eventually { capture.frames >= 4096 }
                main { capture.reset = true; engine!!.seekTo(seekMs) }
            }
            assertTrue(ended.await(20, TimeUnit.SECONDS)); assertNull(failure)
            assertFalse("The seek flushed the sink", capture.reset)
            return capture.bytes.toByteArray() // Before release, which flushes the tap again.
        } finally { main { engine?.release(); PlaybackDiagnostics.pcmTap = null } }
    }

    /**
     * GP-2: an Opus seek decodes pre-roll (RFC 7845 §4.6, OpusSeekHead.PRE_ROLL_US) and drops it, so the capture after the seek is
     * the uninterrupted decode of the whole track from exactly the target frame on, bit for bit, to the end.
     * Targets: the stream start (pre-roll clamped), packet boundaries, mid-packet, and the last pages.
     */
    @Test(timeout = 240_000) fun opusSeeksStartExactlyAtTheTargetBitExact() {
        val file = File(context.cacheDir, "fx6-gp2.opus").apply { writeBytes(SyntheticLibrary.albums.first().tracks.first().bytes("opus")) }
        try {
            val whole = playOpus(file, null, false)
            assertEquals("Uninterrupted decode", 100_003, whole.size / 4)
            val preSkip = 312
            val failures = mutableListOf<String>()
            for (beforePcm in listOf(false, true)) for (target in listOf(0L, 20L, 50L, 1000L, 1013L, 2000L)) {
                val pcm = playOpus(file, target, beforePcm)
                val start = (maxOf(target * 48, preSkip.toLong()) - preSkip).toInt()
                val frames = pcm.size / 4
                fun sample(bytes: ByteArray, i: Int) = (bytes[i].toInt() and 255) or (bytes[i + 1].toInt() shl 8)
                // TS-7: the left channel is bit-exact; the right channel is allowed at most 1 LSB on a few samples (GP-2's 600 ms
                // pre-roll converges to within 1 LSB there, inaudible). Anything more still fails on either channel.
                var first = -1; var last = -1; var mismatched = 0; var maxDiff = 0; var rightLsb = 0
                for (frame in 0 until minOf(frames, 100_003 - start)) for (ch in 0..1) {
                    val d = kotlin.math.abs(sample(pcm, frame * 4 + ch * 2) - sample(whole, (start + frame) * 4 + ch * 2))
                    if (d == 0) continue
                    if (ch == 1 && d == 1) { rightLsb++; continue }
                    if (first < 0) first = frame; last = frame; mismatched++; maxDiff = maxOf(maxDiff, d)
                }
                // Where the capture's tail equals the decode exactly, relative to the expected start (none: 99999).
                val tail = (frames - 1024).coerceAtLeast(0)
                val lag = (-2000..2000).firstOrNull { l ->
                    (0 until 256).all { i ->
                        val x = (tail + i) * 4; val y = (start + l + tail + i) * 4
                        y >= 0 && x + 3 < pcm.size && y + 3 < whole.size && (0..3).all { pcm[x + it] == whole[y + it] }
                    }
                } ?: 99_999
                val case = "seek $target beforePcm=$beforePcm start=$start frames=$frames tailLag=$lag differingSamples=$mismatched first=$first last=$last maxDiff=$maxDiff rightChannelOneLsb=$rightLsb"
                android.util.Log.i("Fx6Seek", case) // Every case logged, so a drift of rightChannelOneLsb shows.
                if (mismatched != 0 || rightLsb > 16 || frames != 100_003 - start || lag != 0) failures += case
            }
            assertTrue("Opus seeks not bit-exact from the target:\n" + failures.joinToString("\n"), failures.isEmpty())
        } finally { file.delete() }
    }

    @Test fun retiredExtractorCannotRestoreItsTrimmingMetadata() {
        val audio = ItemAudioState()
        val id = OccurrenceId()
        val old = audio.beginSource(id)
        audio.fromSource(id, old) { audio.endFrames[id] = 100_003; audio.opusPreSkipFrames[id] = 312; audio.seekFrameOffsets[id] = 123 }
        val current = audio.beginSource(id)
        audio.fromSource(id, old) { fail("Retired source callback was accepted") }
        assertNull(audio.endFrames[id]); assertNull(audio.opusPreSkipFrames[id]); assertNull(audio.seekFrameOffsets[id])
        audio.fromSource(id, current) { audio.mimeTypes[id] = "audio/flac" }
        assertEquals("audio/flac", audio.mimeTypes[id])
    }
}
