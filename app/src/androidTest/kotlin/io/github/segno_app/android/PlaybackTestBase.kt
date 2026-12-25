package io.github.segno_app.android

import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import androidx.media3.common.MimeTypes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.session.MediaController
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.*
import io.github.segno_app.core.playback.*
import io.github.segno_app.core.testing.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.*

/**
 * Shared plumbing of the playback device classes ([PlaybackDeviceTest], [PlaybackSeekReplenishDeviceTest],
 * [PlaybackFormatsDeviceTest]; split from one 21-test class by TS-2): the PCM tap, the stream resolver, the sample-exact
 * FLAC/Opus comparisons and the best-effort AAC/MP3/Vorbis playback check.
 */
@UnstableApi
abstract class PlaybackTestBase {
    protected val instrumentation = InstrumentationRegistry.getInstrumentation()

    protected val context = instrumentation.targetContext

    protected fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

    protected fun await(latch: CountDownLatch) = assertTrue("Playback timed out", latch.await(30, TimeUnit.SECONDS))

    protected fun eventually(check: () -> Boolean) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 10_000
        while (!check()) {
            assertTrue("Condition timed out", android.os.SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(20)
        }
    }

    protected fun streams(server: FakeSegnoServer) = io.github.segno_app.core.testing.UrlMedia.of(server)

    protected class Capture : TeeAudioProcessor.AudioBufferSink {
        val bytes = ByteArrayOutputStream()
        val decoders = java.util.concurrent.CopyOnWriteArrayList<String>()
        var rate = 0
        val rates = java.util.concurrent.CopyOnWriteArraySet<Int>()
        @Volatile var resetOnNextFlush = false
        @Volatile var resets = 0
        @Volatile var framesCaptured = 0
        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
            assertEquals(2, channelCount); assertEquals(C.ENCODING_PCM_16BIT, encoding)
            rate = sampleRateHz
            rates += sampleRateHz
            if (resetOnNextFlush) {
                bytes.reset()
                framesCaptured = 0
                resetOnNextFlush = false
                resets++
            }
        }
        override fun handleBuffer(buffer: ByteBuffer) {
            val chunk = ByteArray(buffer.remaining()); buffer.get(chunk); bytes.write(chunk)
            framesCaptured += chunk.size / 4
        }
    }

    /** Port of ADR-001 analyse.py: locate first/middle/last 4096 frames using normalized xcorr. FLAC and Opus only. */
    protected fun verifyPcm(format: String, capture: Capture, seek: Boolean,
        trackIndices: List<Int> = listOf(0, 1), gains: List<Double> = listOf(1.0, 0.5),
        evidenceSuffix: String = if (seek) "-seek" else "",
        trackFormats: List<String> = trackIndices.map { format },
    ) {
        assertTrue("Audio decoder initialization missing", capture.decoders.isNotEmpty())
        val assets = instrumentation.context.assets
        val manifest = JSONObject(assets.open("gapless/manifest.json").bufferedReader().use { it.readText() })
        val meta = manifest.getJSONObject(format)
        assertEquals(trackFormats.map { manifest.getJSONObject(it).getInt("rate") }.toSet(), capture.rates.toSet())
        val pcm = shorts(capture.bytes.toByteArray())
        // Retain PCM even when a correlation/count assertion fails.
        File(context.getExternalFilesDir(null), "ws-9b-$format$evidenceSuffix.pcm").writeBytes(capture.bytes.toByteArray())
        val tracks = trackIndices.indices.map { manifest.getJSONObject(trackFormats[it]).getJSONArray("tracks").getJSONObject(trackIndices[it]) }
        val skip = if (seek) {
            val seekReference = shorts(assets.open("gapless/$format-seek.s16").use { it.readBytes() })
            val (p, score) = locate(seekReference, pcm.copyOfRange(0, 4096 * 2), 0, 8192)
            assertTrue("$format$evidenceSuffix seek start not found: position=$p score=$score frames=${pcm.size / 2}", score > 0.94)
            p + meta.getInt("rate") / 2 - 4096
        } else 0
        assertEquals("$format$evidenceSuffix frame count", tracks.sumOf { it.getInt("frames") } - skip, pcm.size / 2)
        var start = -skip
        val report = StringBuilder("decoders=${capture.decoders}\n$format seek=$seek skip=$skip frames=${pcm.size / 2}\n")
        for (i in trackIndices.indices) {
            val track = tracks[i]
            val windows = shorts(assets.open("gapless/${track.getString("windows")}").use { it.readBytes() })
            for (w in 0..2) {
                if (seek && i == 0 && w == 0) continue
                val expected = start + track.getJSONArray("offsets").getInt(w)
                val ref = windows.copyOfRange(w * 8192, (w + 1) * 8192)
                val (position, score) = locate(pcm, ref, expected - 1024, expected + 1024)
                assertEquals("$format track $i window $w shifted", expected, position)
                assertTrue("$format correlation $score", score > 0.94)
                var dot = 0.0; var energy = 0.0
                ref.indices.forEach { j -> dot += pcm[position * 2 + j].toDouble() * ref[j]; energy += ref[j].toDouble().pow(2) }
                assertEquals(gains[i], dot / energy, meta.optDouble("gainTolerance", 0.0002))
                report.append("track=${i + 1} window=$w shift=${position - expected} score=$score gain=${dot / energy}\n")
            }
            // Check every signal-bearing frame at both sides of the boundary for a late gain switch.
            for (w in listOf(0, 2)) for (f in 0 until 4096) {
                if (seek && i == 0 && w == 0) continue
                val j = w * 8192 + f * 2
                val channel = if (abs(windows[j].toInt()) >= abs(windows[j + 1].toInt())) 0 else 1
                val reference = windows[j + channel].toInt()
                // Lossless: every boundary sample is exactly the reference times its own item's gain (GP-1:
                // ReplayGain album mode, where both items carry the same gain, has no step to detect otherwise).
                if (trackFormats[i] == "flac") for (c in 0..1) {
                    val q = (start + track.getJSONArray("offsets").getInt(w) + f) * 2 + c
                    assertEquals("Gain at boundary frame $f", windows[j + c] * gains[i], pcm[q].toDouble(), 1.0)
                }
                if (abs(reference) >= 2000 && gains.distinct().size > 1) {
                    val p = (start + track.getJSONArray("offsets").getInt(w) + f) * 2 + channel
                    val ratio = pcm[p].toDouble() / reference
                    // Lossy (Opus) decodes differ slightly sample by sample from the reference.
                    // Detect a neighbouring item's gain, as in the original two-item harness.
                    assertTrue("Wrong item's gain at boundary frame $f",
                        abs(ratio - gains[i]) < gains.filter { it != gains[i] }.minOf { abs(ratio - it) })
                }
            }
            start += track.getInt("frames")
        }
        File(context.getExternalFilesDir(null), "ws-9b-$format$evidenceSuffix.txt").writeText(report.toString())
    }

    protected fun verifyInPlaceSeeks(formats: List<String>, successor: Boolean = true) {
        for (format in formats) for ((backward, target) in listOf(false to 500L, true to 500L)) {
            FakeSegnoServer().use { server ->
                val capture = Capture()
                val playing = CountDownLatch(1)
                val ended = CountDownLatch(1)
                var failure: PlaybackFailure? = null
                var engine: ExoAudioEngine? = null
                val files = (1..2).map { i -> File(context.cacheDir, "in-place-$i.$format").also { file ->
                    file.writeBytes(synthetic(format, i))
                } }
                try {
                    main {
                        PlaybackDiagnostics.pcmTap = capture
                        PlaybackDiagnostics.audioDecoderInitialized = { capture.decoders += it }
                        engine = ExoAudioEngine(context, streams(server)).also { e ->
                            e.listener = AudioEngine.Listener {
                                if (it is EngineEvent.State && it.isPlaying) playing.countDown()
                                if (it is EngineEvent.Advanced) e.updateNext(null)
                                if (it is EngineEvent.Failed) { failure = it.failure; ended.countDown() }
                                if (it is EngineEvent.Ended) ended.countDown()
                            }
                            e.load(EngineItem(OccurrenceId(), TrackSource.CachedFile(files[0].path), 0.0),
                                if (successor) EngineItem(OccurrenceId(), TrackSource.CachedFile(files[1].path), -6.020599913279624) else null,
                                if (backward) 1100 else 0, true)
                        }
                    }
                    await(playing)
                    eventually { capture.framesCaptured >= 4096 }
                    main {
                        assertTrue(if (backward) engine!!.positionMs() > target else engine!!.positionMs() < target)
                        capture.resetOnNextFlush = true
                        engine!!.seekTo(target) // Same loaded, already-playing occurrence; no load/prepare here.
                    }
                    await(ended); assertNull(failure)
                    assertEquals(1, capture.resets)
                    val suffix = "-in-place-${if (backward) "backward" else "forward"}"
                    if (successor) verifyPcm(format, capture, true, evidenceSuffix = suffix)
                    else verifyPcm(format, capture, true, listOf(0), listOf(1.0), "$suffix-last")
                } finally {
                    main { engine?.release(); PlaybackDiagnostics.pcmTap = null; PlaybackDiagnostics.audioDecoderInitialized = null }
                    files.forEach { it.delete() }
                }
            }
        }
    }

    protected fun verifyReplenishment(formats: List<String>) {
        for (format in formats) {
            FakeSegnoServer().use { server ->
                val capture = Capture()
                val ended = CountDownLatch(1)
                var failure: PlaybackFailure? = null
                var engine: ExoAudioEngine? = null
                val advances = mutableListOf<OccurrenceId>()
                val files = (1..2).map { i -> File(context.cacheDir, "replenish-$i.$format").also { file ->
                    file.writeBytes(synthetic(format, i))
                } }
                val indices = if (format == "opus") listOf(0, 1, 0, 1) else listOf(0, 1, 0)
                val items = indices.mapIndexed { i, file ->
                    EngineItem(OccurrenceId(), TrackSource.CachedFile(files[file].path), -6.020599913279624 * i)
                }
                try {
                    main {
                        PlaybackDiagnostics.pcmTap = capture
                        PlaybackDiagnostics.audioDecoderInitialized = { capture.decoders += it }
                        engine = ExoAudioEngine(context, streams(server)).also { e ->
                            e.listener = AudioEngine.Listener {
                                if (it is EngineEvent.Advanced) {
                                    advances += it.to
                                    e.updateNext(items.getOrNull(items.indexOfFirst { item -> item.occurrence == it.to } + 1))
                                }
                                if (it is EngineEvent.Failed) { failure = it.failure; ended.countDown() }
                                if (it is EngineEvent.Ended) ended.countDown()
                            }
                            e.load(items[0], items[1], 0, true)
                        }
                    }
                    await(ended); assertNull(failure)
                    assertEquals(items.drop(1).map { it.occurrence }, advances)
                    verifyPcm(format, capture, false, indices, indices.indices.map { 0.5.pow(it) }, "-replenish")
                } finally {
                    main { engine?.release(); PlaybackDiagnostics.pcmTap = null; PlaybackDiagnostics.audioDecoderInitialized = null }
                    files.forEach { it.delete() }
                }
            }
        }
    }

    /** Synthetic track [i] (1-based) as FLAC or Opus. */
    protected fun synthetic(format: String, i: Int): ByteArray =
        SyntheticLibrary.albums.first().tracks[i - 1].bytes(if (format == "flac") "raw" else "opus")

    /**
     * AAC, MP3 and Vorbis must play, gapless is best effort. A cached pair of [format]
     * ("m4a", "mp3", "vorbis") plays to the end without an error, with one automatic track change, and about as many
     * frames as the two files hold (within 5 %: nothing cut off, nothing played twice). No sample-exact check.
     */
    protected fun verifyPlaysToTheEnd(format: String) {
        val capture = Capture()
        val ended = CountDownLatch(1)
        val advances = java.util.concurrent.atomic.AtomicInteger()
        var failure: PlaybackFailure? = null
        var engine: ExoAudioEngine? = null
        val extension = mapOf("m4a" to "m4a", "mp3" to "mp3", "vorbis" to "ogg").getValue(format)
        val files = (1..2).map { i ->
            val name = "$format-$i.$extension"
            File(context.cacheDir, name).also { target ->
                target.writeBytes(instrumentation.context.assets.open("gapless/$name").use { it.readBytes() })
            }
        }
        try {
            main {
                PlaybackDiagnostics.pcmTap = capture
                PlaybackDiagnostics.audioDecoderInitialized = { capture.decoders += it }
                engine = ExoAudioEngine(context, io.github.segno_app.core.testing.UrlMedia { error("Unexpected remote source") }).also { e ->
                    e.listener = AudioEngine.Listener {
                        if (it is EngineEvent.Advanced) { advances.incrementAndGet(); e.updateNext(null) }
                        if (it is EngineEvent.Failed) { failure = it.failure; ended.countDown() }
                        if (it is EngineEvent.Ended) ended.countDown()
                    }
                    e.load(EngineItem(OccurrenceId(), TrackSource.CachedFile(files[0].path), 0.0),
                        EngineItem(OccurrenceId(), TrackSource.CachedFile(files[1].path), 0.0), 0, true)
                }
            }
            await(ended); assertNull("$format playback failed", failure)
            assertEquals("$format track changes", 1, advances.get())
            assertTrue("$format audio decoder initialization missing", capture.decoders.isNotEmpty())
            val meta = JSONObject(instrumentation.context.assets.open("gapless/manifest.json").bufferedReader().use { it.readText() })
                .getJSONObject(format)
            assertEquals("$format output rate", setOf(meta.getInt("rate")), capture.rates.toSet())
            val expected = (0..1).sumOf { meta.getJSONArray("tracks").getJSONObject(it).getInt("frames") }
            val frames = capture.bytes.size() / 4
            assertTrue("$format played $frames frames of $expected", abs(frames - expected) <= expected / 20)
            File(context.getExternalFilesDir(null), "sg4b-$format-plays.txt")
                .writeText("decoders=${capture.decoders}\n$format frames=$frames expected=$expected advances=${advances.get()}\n")
        } finally {
            main { engine?.release(); PlaybackDiagnostics.pcmTap = null; PlaybackDiagnostics.audioDecoderInitialized = null }
            files.forEach { it.delete() }
        }
    }

    protected fun shorts(bytes: ByteArray): ShortArray = ShortArray(bytes.size / 2).also {
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it)
    }

    protected fun locate(pcm: ShortArray, ref: ShortArray, lo: Int, hi: Int): Pair<Int, Double> {
        var best = -1; var score = -1.0
        val y = DoubleArray(ref.size / 2) { ref[it * 2].toDouble() + ref[it * 2 + 1] }
        val norm = y.sumOf { it * it }
        for (p in max(0, lo)..min(hi, (pcm.size - ref.size) / 2)) {
            var dot = 0.0; var energy = 0.0
            for (f in y.indices) {
                val x = pcm[(p + f) * 2].toDouble() + pcm[(p + f) * 2 + 1]
                dot += x * y[f]; energy += x * x
            }
            val ncc = dot / sqrt(max(energy, 1e-9) * norm)
            if (ncc > score) { best = p; score = ncc }
        }
        return best to score
    }
}
