package io.github.segno_app.android

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.test.platform.app.InstrumentationRegistry
import io.github.segno_app.android.playback.*
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.playback.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.log10
import kotlin.math.max

/**
 * GP-1: QA-Segno's "Gapless" albums in AAC, MP3 and Opus (docs/qa-server.md), streamed as originals.
 * The lossless "Gapless FLAC" capture of the same signal is the reference and Opus (48 kHz) decodes to its exact sample
 * count: both are hard gates. AAC and MP3 must play to the end (within 5 % of the reference length); their boundary
 * shifts are only reported, gapless is best effort for them. Vorbis is left out: Media3's
 * Ogg Vorbis decode gives about 17 extra frames per track (a known Media3 limit, near-gapless), not an app regression. Runs with `run_instrumentation.py
 * --qa` (SegnoQa); skipped when QA-Segno cannot be reached.
 */
@UnstableApi
class Gp1QaGaplessDeviceTest {
    /** docs/rules/devices.md: QA-Segno is shared state. Each Gapless album plays to its end (about 30 s), but through the
     *  engine only: no Connect queue, no lease, no plays outbox, so Segno hears nothing and writes no resume point or play.
     *  The rule checks the baseline before and that the live queue and the points are unchanged after. */
    @get:Rule val qa = SegnoQaState()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private class Capture : TeeAudioProcessor.AudioBufferSink {
        val bytes = ByteArrayOutputStream()
        val decoders = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {}
        override fun handleBuffer(buffer: ByteBuffer) {
            val chunk = ByteArray(buffer.remaining()); buffer.get(chunk); bytes.write(chunk)
        }
    }

    private fun play(items: List<EngineItem>, resolver: io.github.segno_app.core.segno.MediaRequests): Capture {
        val capture = Capture()
        val ended = CountDownLatch(1)
        var failure: PlaybackFailure? = null
        var engine: ExoAudioEngine? = null
        try {
            main {
                PlaybackDiagnostics.pcmTap = capture
                PlaybackDiagnostics.audioDecoderInitialized = { capture.decoders += it }
                engine = ExoAudioEngine(context, resolver).also { e ->
                    e.listener = AudioEngine.Listener {
                        if (it is EngineEvent.Advanced) {
                            e.updateNext(items.getOrNull(items.indexOfFirst { item -> item.occurrence == it.to } + 1))
                        }
                        if (it is EngineEvent.Failed) { failure = it.failure; ended.countDown() }
                        if (it is EngineEvent.Ended) ended.countDown()
                    }
                    e.load(items[0], items[1], 0, true)
                }
            }
            assertTrue("Playback timed out", ended.await(90, TimeUnit.SECONDS))
            assertNull(failure)
        } finally {
            main { engine?.release(); PlaybackDiagnostics.pcmTap = null; PlaybackDiagnostics.audioDecoderInitialized = null }
        }
        return capture
    }

    // Under run_instrumentation.py's 540 s cap with room for the install and SegnoQaState's cleanup (up to about 3 min),
    // so the cleanup runs before the host stops the process.
    @Test(timeout = 360_000) fun qaGaplessFlacAndOpusAreSampleExactAndAacAndMp3PlayThrough() {
        val app = context.applicationContext as SegnoApp
        val sessions = app.sessions
        val session = SegnoQa.signIn(sessions)
        try {
            SegnoQa.awaitIndex(app, session)
            // The albums come from Segno's `/search` (its ranking), their songs from the index (§5.2 order).
            val albums = runBlocking { session.segno.search("Gapless", artistLimit = 1, albumLimit = 20, songLimit = 1).albums }
            val reader = io.github.segno_app.core.segno.IndexReader(app.libraryStore(session.accountKey))
            val resolver = app.sessionMedia(session)
            val counts = intArrayOf(441_001, 352_807, 529_213) // docs/qa-server.md
            val opusCounts = intArrayOf(480_002, 384_008, 576_015) // Opus decodes at 48 kHz
            val captures = listOf("FLAC", "AAC", "MP3", "Opus").associateWith { name ->
                val album = albums.firstOrNull { it.name == "Gapless $name" }
                assertNotNull("QA-Segno has the Gapless $name album", album)
                qa.albums(album!!.id)
                val songs = runBlocking { reader.album(album!!.id).first() }?.songs.orEmpty()
                assertEquals("Gapless $name songs", 3, songs.size)
                val capture = play(songs.map { EngineItem(OccurrenceId(), TrackSource.Remote(it.id, StreamFormat.RAW), 0.0) }, resolver)
                shorts(capture.bytes.toByteArray())
            }
            val reference = captures.getValue("FLAC")
            assertEquals("FLAC frame count", counts.sum(), reference.size / 2)
            val report = StringBuilder()
            val failures = mutableListOf<String>()
            val opus = captures.getValue("Opus")
            report.append("Opus frames=${opus.size / 2}\n")
            if (opus.size / 2 != opusCounts.sum()) failures += "Opus frame count ${opus.size / 2}, expected ${opusCounts.sum()}"
            for (name in listOf("AAC", "MP3")) {
                val pcm = captures.getValue(name)
                report.append("$name frames=${pcm.size / 2}")
                // Best effort: played to the end, nothing cut off or repeated; the boundary shifts are reported only.
                if (kotlin.math.abs(pcm.size / 2 - counts.sum()) > counts.sum() / 20) failures += "$name frame count ${pcm.size / 2}, expected about ${counts.sum()}"
                // The AAC encoder leaves artefacts at the start of every file (about 20 dB, also in a desktop decode), so
                // align on the next block. The shift with the least residual is the error (before GP-1: +342 and +808 frames).
                for (boundary in listOf(0, counts[0], counts[0] + counts[1])) {
                    val from = boundary + 4096
                    var bestShift = 0; var best = -1e9
                    for (shift in -2600..2600) {
                        val snr = snr(pcm, reference, from + shift, from, 2048)
                        if (snr > best) { best = snr; bestShift = shift }
                    }
                    report.append(" boundary=$boundary shift=$bestShift snr=${"%.1f".format(best)}")
                }
                report.append('\n')
            }
            File(context.getExternalFilesDir(null), "gp1-qa-gapless.txt").writeText(report.toString())
            instrumentation.sendStatus(0, android.os.Bundle().apply { putString("gp1-qa", report.toString()) })
            assertTrue(failures.joinToString("\n"), failures.isEmpty())
        } finally { runBlocking { sessions.signOut() } }
    }

    private fun shorts(bytes: ByteArray) = ShortArray(bytes.size / 2).also {
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(it)
    }

    /** Signal-to-residual ratio of x against the reference, in dB; very low when misaligned. */
    private fun snr(x: ShortArray, ref: ShortArray, xFrom: Int, refFrom: Int, frames: Int): Double {
        if (xFrom < 0 || (xFrom + frames) * 2 > x.size || (refFrom + frames) * 2 > ref.size) return -99.0
        var signal = 0.0; var noise = 0.0
        for (i in 0 until frames * 2) {
            val r = ref[refFrom * 2 + i].toDouble(); val d = x[xFrom * 2 + i] - r
            signal += r * r; noise += d * d
        }
        return 10 * log10(max(signal, 1e-9) / max(noise, 1e-9))
    }
}
