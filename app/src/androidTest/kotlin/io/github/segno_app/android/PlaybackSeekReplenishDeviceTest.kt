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

/** In-place seeks, successor replenishment and cached/streamed transitions, sample-exact for FLAC and Opus. Shared helpers: [PlaybackTestBase]. */
@UnstableApi
class PlaybackSeekReplenishDeviceTest : PlaybackTestBase() {
    @Test fun playingOccurrenceCanSeekForwardAndBackwardWithoutTrimOrGainDrift() =
        verifyInPlaceSeeks(listOf("flac", "opus"))

    @Test fun successorReplenishedDuringAdvanceKeepsThreeItemPcmAndDistinctGainsExact() =
        verifyReplenishment(listOf("flac", "opus"))

    @Test fun cachedStreamedCachedTransitionsWriteThroughAndStaySampleExact() {
        for (format in listOf(StreamFormat.RAW, StreamFormat.OPUS_128)) {
            FakeSegnoServer(streamMode = FakeSegnoServer.StreamMode.CHUNKED).use { server ->
                val directory = File(context.cacheDir, "p44-pcm-${format.name}").apply { deleteRecursively() }
                val cache = deviceTrackCache(directory)
                val key = io.github.segno_app.core.cache.TrackKey("track-1", format)
                plantCopy(cache, key, SyntheticLibrary.albums.first().tracks.first().bytes(if (format == StreamFormat.RAW) "raw" else "opus"), null)
                val capture = Capture()
                val ended = CountDownLatch(1)
                var failure: PlaybackFailure? = null
                var engine: ExoAudioEngine? = null
                val items = listOf(
                    TrackSource.CachedFile(cache.find(key)!!.path),
                    TrackSource.Remote("track-2", format),
                    TrackSource.CachedFile(cache.find(key)!!.path),
                ).mapIndexed { index, source -> EngineItem(OccurrenceId(), source, -6.020599913279624 * index) }
                try {
                    main {
                        PlaybackDiagnostics.pcmTap = capture
                        PlaybackDiagnostics.audioDecoderInitialized = { capture.decoders += it }
                        engine = ExoAudioEngine(context, streams(server)).also { e ->
                            e.listener = AudioEngine.Listener {
                                if (it is EngineEvent.Advanced) e.updateNext(if (it.to == items[1].occurrence) items[2] else null)
                                if (it is EngineEvent.Failed) { failure = it.failure; ended.countDown() }
                                if (it is EngineEvent.Ended) ended.countDown()
                            }
                            e.load(items[0], items[1], 0, true)
                        }
                    }
                    await(ended); assertNull(failure)
                    verifyPcm(if (format == StreamFormat.RAW) "flac" else "opus", capture, false,
                        listOf(0, 1, 0), listOf(1.0, 0.5, 0.25), "-p44-cache-stream-cache")
                    val streamed = cache.find(io.github.segno_app.core.cache.TrackKey("track-2", format))
                    // BF-1: the player stream never writes the cache; the Prefetcher owns every cache write.
                    assertNull("The player stream wrote the cache", streamed)
                } finally { main { engine?.release(); PlaybackDiagnostics.pcmTap = null; PlaybackDiagnostics.audioDecoderInitialized = null }; directory.deleteRecursively() }
            }
        }
    }

    @Test fun seekPastEndUsesDecodedDurationAndNextFailureDoesNotInterruptCurrent() {
        FakeSegnoServer().use { server ->
            var engine: ExoAudioEngine? = null
            val ready = CountDownLatch(1)
            val failedNext = CountDownLatch(1)
            val ended = CountDownLatch(1)
            val first = EngineItem(OccurrenceId(), TrackSource.Remote("track-1", StreamFormat.RAW), 0.0)
            val missing = EngineItem(OccurrenceId(), TrackSource.CachedFile(File(context.cacheDir, "missing.flac").path), 0.0)
            var currentFailed = false
            try {
                main {
                    engine = ExoAudioEngine(context, streams(server)).also { e ->
                        e.listener = AudioEngine.Listener {
                            if (it is EngineEvent.State && !it.isBuffering) ready.countDown()
                            if (it is EngineEvent.Failed) {
                                if (it.occurrence == missing.occurrence) failedNext.countDown() else currentFailed = true
                            }
                            if (it is EngineEvent.Ended) ended.countDown()
                        }
                        e.load(first, missing, 0, true)
                    }
                }
                await(ready); await(failedNext)
                assertFalse(currentFailed)
                // The current item is still playing and reaches its own end after next is dropped.
                await(ended)
                assertFalse(currentFailed)
                main { engine!!.load(first.copy(occurrence = OccurrenceId()), null, 0, false) }
                Thread.sleep(500)
                main { engine!!.seekTo(Long.MAX_VALUE) }
                eventually { engine!!.positionMs() in 2082L..2084L }
            } finally { main { engine?.release() } }
        }
    }
}
