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

/** Gapless trim and sink configuration: sample-exact FLAC/Opus transitions, Opus/MP3 trim and padding, the sink reconfiguration cases. Shared helpers: [PlaybackTestBase]. */
@UnstableApi
class PlaybackDeviceTest : PlaybackTestBase() {
    @Test fun flacRangeAndOpusChunkedAreSampleExactWithPerItemGain() {
        opusTrimUsesFirstAudibleBufferAfterAnEmptyFlush()
        for (format in listOf(StreamFormat.RAW, StreamFormat.OPUS_128)) for (seek in listOf(false, true)) {
            FakeSegnoServer().use { server ->
                val capture = Capture()
                val ended = CountDownLatch(1)
                val advanced = mutableListOf<EngineEvent>()
                var engine: ExoAudioEngine? = null
                var failure: PlaybackFailure? = null
                val cached = File(context.cacheDir, "ws-9b.${if (format == StreamFormat.RAW) "flac" else "opus"}")
                if (seek) cached.writeBytes(SyntheticLibrary.albums.first().tracks.first().bytes(if (format == StreamFormat.RAW) "raw" else "opus"))
                val first = EngineItem(OccurrenceId(), if (seek) TrackSource.CachedFile(cached.path) else TrackSource.Remote("track-1", format), 0.0)
                val second = EngineItem(OccurrenceId(), TrackSource.Remote("track-2", format), -6.020599913279624)
                try {
                    main {
                        PlaybackDiagnostics.pcmTap = capture
                        PlaybackDiagnostics.audioDecoderInitialized = { capture.decoders += it }
                        engine = ExoAudioEngine(context, streams(server)).also { e ->
                            e.listener = AudioEngine.Listener {
                                advanced += it
                                if (it is EngineEvent.Advanced) e.updateNext(null)
                                if (it is EngineEvent.Failed) { failure = it.failure; ended.countDown() }
                                if (it is EngineEvent.Ended) ended.countDown()
                            }
                            e.load(first, second, if (seek) 500 else 0, true)
                        }
                    }
                    await(ended)
                    assertNull(failure)
                    val transitionIndex = advanced.indexOfFirst { it is EngineEvent.Advanced }
                    assertTrue(transitionIndex >= 0)
                    assertTrue("State must immediately follow Advanced", advanced[transitionIndex + 1] is EngineEvent.State)
                    assertEquals(second.occurrence, (advanced[transitionIndex + 1] as EngineEvent.State).occurrence)
                    assertTrue((advanced[transitionIndex + 1] as EngineEvent.State).isPlaying)
                    verifyPcm(if (format == StreamFormat.RAW) "flac" else "opus", capture, seek)
                } finally {
                    main { engine?.release(); PlaybackDiagnostics.pcmTap = null; PlaybackDiagnostics.audioDecoderInitialized = null }
                    cached.delete()
                }
            }
        }
    }

    /** The decoder can consume the first 312-frame pre-skip buffer before our first input. */
    private fun opusTrimUsesFirstAudibleBufferAfterAnEmptyFlush() {
        for (firstAudibleTimestampUs in listOf(500_000L, 506_500L)) {
            val item = EngineItem(OccurrenceId(), TrackSource.CachedFile("synthetic.opus"), 0.0)
            val state = ItemAudioState().apply {
                opusPreSkipFrames[item.occurrence] = 312
                mimeTypes[item.occurrence] = MimeTypes.AUDIO_OPUS
                endFrames[item.occurrence] = 100_003 // Synthetic fixture's final granule minus pre-skip.
                presentationTimeUs = 500_000
            }
            val media = MediaItem.Builder().setUri("segno://synthetic").setTag(item).build()
            val timeline = androidx.media3.exoplayer.source.SinglePeriodTimeline(
                2_100_000L, true, false, false, null, media)
            val processor = ItemAudioProcessor(state)
            processor.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
            processor.flush(androidx.media3.common.audio.AudioProcessor.StreamMetadata.Builder()
                .setTimeline(timeline).setPeriodUid(timeline.getUidOfPeriod(0)).build())
            processor.queueInput(ByteBuffer.allocateDirect(0))
            state.presentationTimeUs = firstAudibleTimestampUs
            processor.queueInput(ByteBuffer.allocateDirect(100_003 * 4))
            val audibleStart = firstAudibleTimestampUs * 48_000 / 1_000_000 - 312
            assertEquals("Opus cap must use the first audible input timestamp", 100_003L - audibleStart,
                processor.output.remaining().toLong() / 4)
            processor.reset()
        }
    }

    /** ID2-5556/ID3: C2SoftOpusDec's short pre-skip buffer, and its later early-labelled outputs. */
    @Test fun opusTrimReanchorsAfterAShortPreSkipBuffer() {
        val item = EngineItem(OccurrenceId(), TrackSource.CachedFile("synthetic.opus"), 0.0)
        val state = ItemAudioState().apply {
            opusPreSkipFrames[item.occurrence] = 312
            mimeTypes[item.occurrence] = MimeTypes.AUDIO_OPUS
            endFrames[item.occurrence] = 100_003
        }
        val media = MediaItem.Builder().setUri("segno://synthetic").setTag(item).build()
        val timeline = androidx.media3.exoplayer.source.SinglePeriodTimeline(2_100_000L, true, false, false, null, media)
        val processor = ItemAudioProcessor(state)
        processor.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        state.presentationTimeUs = 500_000
        processor.flush(androidx.media3.common.audio.AudioProcessor.StreamMetadata.Builder()
            .setTimeline(timeline).setPeriodUid(timeline.getUidOfPeriod(0)).build())
        // Packet at granule 24000 (audible frame 23688) loses its first 312 frames to pre-skip.
        processor.queueInput(ByteBuffer.allocateDirect(648 * 4))
        var frames = processor.output.remaining() / 4
        state.presentationTimeUs = 520_000 // Next packet: audible frame 24648.
        processor.queueInput(ByteBuffer.allocateDirect(80_000 * 4))
        frames += processor.output.remaining() / 4
        assertEquals("Audible frames 24000 until the final granule", 100_003 - 24_000, frames)

        // ID3: swcodec 372042380 labels outputs early by the discarded pre-skip (OpusCodecAdapter
        // publishes the 6.5 ms correction), and Media3 applies a gapless successor's stream offset
        // only after the successor's first buffer, which still carries the predecessor's offset.
        val successor = EngineItem(OccurrenceId(), TrackSource.CachedFile("successor.opus"), 0.0)
        state.opusPreSkipFrames[successor.occurrence] = 312
        state.mimeTypes[successor.occurrence] = MimeTypes.AUDIO_OPUS
        state.endFrames[successor.occurrence] = 100_003
        val next = androidx.media3.exoplayer.source.SinglePeriodTimeline(2_100_000L, true, false, false, null,
            MediaItem.Builder().setUri("segno://successor").setTag(successor).build())
        processor.reset()
        processor.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        state.outputStreamOffsetUs = 0
        state.outputStreamOffsetPending = true
        state.opusOutputShiftUs = 6_500
        state.presentationTimeUs = 2_089_895 // The predecessor's duration: stale against offset 0.
        processor.flush(androidx.media3.common.audio.AudioProcessor.StreamMetadata.Builder()
            .setTimeline(next).setPeriodUid(next.getUidOfPeriod(0)).build())
        processor.queueInput(ByteBuffer.allocateDirect(648 * 4))
        frames = processor.output.remaining() / 4
        state.outputStreamOffsetPending = false
        state.outputStreamOffsetUs = 2_089_895
        state.presentationTimeUs = 2_089_895 + 13_500 // Audible frame 648, labelled 6.5 ms early.
        processor.queueInput(ByteBuffer.allocateDirect(100_000 * 4))
        frames += processor.output.remaining() / 4
        assertEquals("Every audible frame of the successor, no end padding", 100_003, frames)
    }

    /**
     * B-2: MP3 padding is removed by count (LAME/iTunSMPB), never by a duration or a
     * seek-estimated timestamp. Runs Media3's TrimmingAudioProcessor ahead of ours, as the sink does.
     */
    @Test fun mp3PaddingIsDroppedByCountAtEveryKindOfEndOfStream() {
        paddingIsDroppedByCount(MimeTypes.AUDIO_MPEG, delay = 1105, padding = 540)
        // GP-1: iTunSMPB AAC (Apple encoder: delay 2112) uses the same hold-back.
        paddingIsDroppedByCount(MimeTypes.AUDIO_AAC, delay = 2112, padding = 219)
    }

    private fun paddingIsDroppedByCount(mime: String, delay: Int, padding: Int) {
        val audible = 20_000
        val item = EngineItem(OccurrenceId(), TrackSource.CachedFile("synthetic"), 0.0)
        val state = ItemAudioState().apply {
            mimeTypes[item.occurrence] = mime
            encoderDelayFrames[item.occurrence] = delay
            encoderPaddingFrames[item.occurrence] = padding
            presentationTimeUs = 1_234_567 // Deliberately not a sample-exact position.
        }
        val timeline = androidx.media3.exoplayer.source.SinglePeriodTimeline(2_000_000L, true, false, false, null,
            MediaItem.Builder().setUri("segno://synthetic").setTag(item).build())
        val metadata = androidx.media3.common.audio.AudioProcessor.StreamMetadata.Builder()
            .setTimeline(timeline).setPeriodUid(timeline.getUidOfPeriod(0)).build()
        val format = androidx.media3.common.audio.AudioProcessor.AudioFormat(44_100, 2, C.ENCODING_PCM_16BIT)
        val trimming = androidx.media3.exoplayer.audio.TrimmingAudioProcessor()
        val pipeline = androidx.media3.common.audio.AudioProcessingPipeline(
            com.google.common.collect.ImmutableList.of(trimming, ItemAudioProcessor(state)))
        fun drain(endOfStream: Boolean, input: Int, terminal: Boolean = true): Int {
            var frames = 0
            var queued = 0
            while (queued < input) {
                val chunk = minOf(1152, input - queued)
                val buffer = ByteBuffer.allocateDirect(chunk * 4).order(ByteOrder.LITTLE_ENDIAN)
                while (buffer.hasRemaining()) buffer.putShort(1000)
                buffer.flip()
                pipeline.queueInput(buffer)
                assertFalse(buffer.hasRemaining())
                queued += chunk
                while (true) { val out = pipeline.output; if (!out.hasRemaining()) break; frames += out.remaining() / 4; out.position(out.limit()) }
            }
            if (endOfStream) {
                state.playingToEndOfStream = terminal // ItemAudioSink.playToEndOfStream()
                pipeline.queueEndOfStream()
                repeat(10) { val out = pipeline.output; frames += out.remaining() / 4; out.position(out.limit()) }
                assertTrue(pipeline.isEnded)
            }
            return frames
        }
        fun configure() { trimming.setTrimFrameCount(delay, padding); pipeline.configure(format) }

        // End of the queue, or a renderer switch: the sink plays to end of stream, unconfigured.
        configure(); pipeline.flush(metadata)
        assertEquals("End of stream", audible, drain(true, delay + audible + padding))
        // Gapless transition: the successor's configuration is pending while the sink drains.
        configure(); pipeline.flush(metadata)
        var frames = drain(false, delay + audible + padding)
        configure()
        frames += drain(true, 0, terminal = false)
        assertEquals("Gapless transition", audible, frames)
        // Mid-item drain (discontinuity, parameter change): flushed without reconfiguration and
        // continued. The trimmer releases audible frames there, so ours must keep them too.
        configure(); pipeline.flush(metadata)
        frames = drain(true, delay + 5_000, terminal = false)
        assertEquals("Mid-item drain", 5_000, frames)
        pipeline.flush(metadata)
        frames += drain(true, audible - 5_000 + padding)
        assertEquals("Mid-item drain, then the end", audible, frames)
        // Extractor seek (Xing/MLLT time estimate): the tail still loses exactly the padding.
        configure(); pipeline.flush(metadata)
        drain(false, 5_000)
        state.inPlaceSeeks += item.occurrence
        pipeline.flush(metadata)
        assertEquals("After an in-place seek", 12_345 - delay, drain(true, 12_345 + padding))
        pipeline.reset()
    }

    /** Two single-period windows A and B (a minimal playlist timeline for sink-level tests). */
    private class TwoItemTimeline(private val items: List<MediaItem>, private val id: Int = 0) : androidx.media3.common.Timeline() {
        override fun getWindowCount() = items.size
        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window =
            window.set(windowIndex, items[windowIndex], null, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET, true, false, null,
                0, 2_000_000, windowIndex, windowIndex, 0)
        override fun getPeriodCount() = items.size
        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
            period.set(getUidOfPeriod(periodIndex), getUidOfPeriod(periodIndex), periodIndex, 2_000_000, 0)
        // Each playlist has its own period uids, as Media3's have.
        override fun getIndexOfPeriod(uid: Any) = (uid as? Int)?.minus(id * 10)?.takeIf { it in items.indices } ?: C.INDEX_UNSET
        override fun getUidOfPeriod(periodIndex: Int): Any = id * 10 + periodIndex
    }

    /**
     * GP-1: duplicate configurations around stream-offset events, at the sink level (real DefaultAudioSink,
     * our processor, delay 1024). Each case counts the frames that pass the delay trim.
     */
    @Test fun sinkConfigurationSequencesAroundStreamOffsets() {
        val a = EngineItem(OccurrenceId(), TrackSource.CachedFile("a.m4a"), 0.0)
        val b = EngineItem(OccurrenceId(), TrackSource.CachedFile("b.m4a"), 0.0)
        val items = listOf(a, b).mapIndexed { i, item -> MediaItem.Builder().setUri("segno://$i").setTag(item).build() }
        val timeline = TwoItemTimeline(items)
        val format = androidx.media3.common.Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setPcmEncoding(C.ENCODING_PCM_16BIT).setChannelCount(2).setSampleRate(44_100).setEncoderDelay(1024).build()
        fun config(period: Int, windowSequence: Long = period.toLong(), tl: androidx.media3.common.Timeline = timeline) =
            androidx.media3.exoplayer.audio.AudioSink.AudioSinkConfig.Builder(format)
                .setTimeline(tl).setMediaPeriodId(androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(tl.getUidOfPeriod(period), windowSequence)).build()
        var lastSample = 0
        fun run(name: String, expectedFrames: Int, afterLoad: Boolean = false, mime: String = MimeTypes.AUDIO_AAC,
            steps: (ItemAudioSink, (Int) -> Unit, ItemAudioState) -> Unit): ItemAudioState {
            val capture = Capture()
            val state = ItemAudioState().apply {
                mimeTypes[a.occurrence] = mime; mimeTypes[b.occurrence] = mime
                gains[b.occurrence] = -6.020599913279624
                if (afterLoad) loadedFirst = items[0] // ExoAudioEngine.load: the loaded current item's MediaItem
            }
            main {
                val sink = ItemAudioSink(androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf(ItemAudioProcessor(state), TeeAudioProcessor(capture))).build(), state)
                var timeUs = 0L
                try {
                    steps(sink, { count ->
                        repeat(count) {
                            val buffer = ByteBuffer.allocateDirect(1024 * 4).order(ByteOrder.nativeOrder())
                            while (buffer.hasRemaining()) buffer.putShort(1000)
                            buffer.flip()
                            var attempts = 0
                            while (!sink.handleBuffer(buffer, timeUs, 1)) {
                                assertTrue("$name: sink did not accept a buffer", ++attempts < 100)
                                Thread.sleep(5)
                            }
                            timeUs += 23_220
                        }
                    }, state)
                } finally { sink.reset(); sink.release() }
            }
            assertEquals(name, expectedFrames, capture.framesCaptured)
            val pcm = capture.bytes.toByteArray()
            lastSample = if (pcm.size >= 2) ByteBuffer.wrap(pcm, pcm.size - 2, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() else 0
            return state
        }
        // ID2-5556, offset before the first configure: the same item's identical configure does not trim again.
        run("offset, configure, identical configure", 3 * 1024) { sink, buffers, _ ->
            sink.setOutputStreamOffsetUs(0); sink.configure(config(0)); buffers(2); sink.configure(config(0)); buffers(2)
        }
        // The same with the offset after the first configure.
        run("configure, offset, identical configure", 3 * 1024) { sink, buffers, _ ->
            sink.configure(config(0)); sink.setOutputStreamOffsetUs(0); buffers(2); sink.configure(config(0)); buffers(2)
        }
        // Repeat-one: the same period in a new window instance (new sequence number) is a new item: trimmed again.
        run("repeat-one: new offset, same period, new window sequence", 2 * 1024) { sink, buffers, _ ->
            sink.setOutputStreamOffsetUs(0); sink.configure(config(0)); buffers(2)
            sink.setOutputStreamOffsetUs(46_440); sink.configure(config(0, windowSequence = 7)); buffers(2)
        }
        // A seek flushes without a new configuration: no delay trim afterwards, and an identical configure is skipped.
        run("seek, identical configure", 1024 + 2 * 1024) { sink, buffers, _ ->
            sink.setOutputStreamOffsetUs(0); sink.configure(config(0)); buffers(2); sink.flush(); sink.configure(config(0)); buffers(2)
        }
        // Media3's enable order (BaseRenderer.enable): replaceStream applies the first stream's offset (recorded with
        // its period, as StreamRecordingRenderer does), then resetPosition flushes the sink. A stream read later only
        // reaches the sink when its output starts.
        fun ItemAudioSink.stream(state: ItemAudioState, offsetUs: Long, period: Int, tl: androidx.media3.common.Timeline = timeline) {
            state.recordStream(offsetUs, tl.getUidOfPeriod(period)); setOutputStreamOffsetUs(offsetUs)
        }
        fun ItemAudioSink.enable(state: ItemAudioState, offsetUs: Long, tl: androidx.media3.common.Timeline = timeline) {
            stream(state, offsetUs, 0, tl); flush()
        }
        // Late attribution: the first configure of a load carries the successor's (reading) period id while the
        // first period's stream is output. The successor's own configure follows its stream.
        val state = run("first configure after a load labelled with the successor", 2 * 1024, afterLoad = true) { sink, buffers, st ->
            sink.enable(st, 0); sink.configure(config(1)); buffers(2)
            sink.stream(st, 46_440, 1); sink.configure(config(1)); buffers(2)
        }
        assertTrue("The outgoing audio was attributed to the successor", state.encoderDelayFrames.containsKey(a.occurrence))
        // The remapped item's decoder repeats its (successor-labelled) format without a new offset
        // (ID2-5556): a duplicate, not the successor. The successor's own configure follows its stream.
        val duplicate = run("late-labelled configure, then its duplicate", 1024 + 2048, afterLoad = true) { sink, buffers, st ->
            sink.enable(st, 0); sink.configure(config(1)); buffers(2)
            sink.configure(config(1)); buffers(2)
        }
        assertFalse("The duplicate was taken for the successor", duplicate.encoderDelayFrames.containsKey(b.occurrence))
        val repeated = run("late-labelled configure, its duplicate, then the successor", 1024 + 2048 + 1024, afterLoad = true) { sink, buffers, st ->
            sink.enable(st, 0); sink.configure(config(1)); buffers(2)
            sink.configure(config(1)); buffers(2)
            sink.stream(st, 92_880, 1); sink.configure(config(1)); buffers(2)
        }
        assertTrue(repeated.encoderDelayFrames.containsKey(a.occurrence) && repeated.encoderDelayFrames.containsKey(b.occurrence))
        // gp-1d: the first item produced no output (too short, undecodable). In Media3's order its offset is
        // applied, then the flush, then the successor's stream and configure: the successor keeps its period and gain.
        val skipped = run("first item without output", 1024, afterLoad = true) { sink, buffers, st ->
            sink.enable(st, 0); sink.stream(st, 46_440, 1); sink.configure(config(1)); buffers(2)
        }
        assertFalse("The successor was attributed to the silent first item", skipped.encoderDelayFrames.containsKey(a.occurrence))
        assertEquals("The successor's gain", 500, lastSample)
        // A second load on a reused sink (Media3 may keep the renderer and only flush the sink).
        val a2 = EngineItem(OccurrenceId(), TrackSource.CachedFile("a.m4a"), 0.0)
        val b2 = EngineItem(OccurrenceId(), TrackSource.CachedFile("b.m4a"), 0.0)
        val items2 = listOf(a2, b2).mapIndexed { i, item -> MediaItem.Builder().setUri("segno://$i").setTag(item).build() }
        val timeline2 = TwoItemTimeline(items2, 2)
        val reload = run("late-labelled first configure of a second load on a reused sink", 2 * 1024, afterLoad = true) { sink, buffers, st ->
            sink.enable(st, 0); sink.configure(config(0)); buffers(2)
            st.mimeTypes[a2.occurrence] = MimeTypes.AUDIO_AAC; st.mimeTypes[b2.occurrence] = MimeTypes.AUDIO_AAC
            st.loadedFirst = items2[0]
            sink.enable(st, 1_000_000, timeline2); sink.configure(config(1, tl = timeline2)); buffers(2)
        }
        assertTrue("The reload's outgoing audio went to its successor",
            reload.encoderDelayFrames.containsKey(a2.occurrence) && !reload.encoderDelayFrames.containsKey(b2.occurrence))
        // gp-1c: loadedFirst is published on the main thread before Media3 processes setMediaSources, so an
        // old playlist's stream offset can arrive in between. It is the old playlist's period, not the new load's.
        val late = run("an old offset after the new load is published", 2 * 1024, afterLoad = true) { sink, buffers, st ->
            sink.stream(st, -5_000_000, 1, timeline2)
            sink.enable(st, 0); sink.configure(config(1)); buffers(2)
            sink.stream(st, 46_440, 1); sink.configure(config(1)); buffers(2)
        }
        assertTrue("An old offset disabled the new load's attribution",
            late.encoderDelayFrames.containsKey(a.occurrence) && late.encoderDelayFrames.containsKey(b.occurrence))
        // Rapid reload: two loads published before Media3 processes either, then a source replacement.
        val a3 = EngineItem(OccurrenceId(), TrackSource.CachedFile("a.m4a"), 0.0)
        val items3 = listOf(a3, b2).mapIndexed { i, item -> MediaItem.Builder().setUri("segno://3$i").setTag(item).build() }
        val replaced = a3.copy(source = TrackSource.CachedFile("a-original.m4a")) // replaceCurrentSource keeps the occurrence
        val items4 = listOf(replaced, b2).mapIndexed { i, item -> MediaItem.Builder().setUri("segno://4$i").setTag(item).build() }
        val rapid = run("rapid reload, then a source replacement", 4 * 1024, afterLoad = true) { sink, buffers, st ->
            for (item in listOf(a3, b2)) st.mimeTypes[item.occurrence] = MimeTypes.AUDIO_AAC
            st.loadedFirst = items2[0]; st.loadedFirst = items3[0]
            sink.enable(st, -5_000_000, timeline2) // The first reload's playlist, superseded before any output.
            sink.enable(st, 0, TwoItemTimeline(items3, 3)); sink.configure(config(1, tl = TwoItemTimeline(items3, 3))); buffers(2)
            st.loadedFirst = items4[0]
            sink.enable(st, 100_000, TwoItemTimeline(items4, 4)); sink.configure(config(1, tl = TwoItemTimeline(items4, 4))); buffers(4)
        }
        assertFalse("The reloads' outgoing audio went to the successor", rapid.encoderDelayFrames.containsKey(b2.occurrence))
        assertTrue(rapid.encoderDelayFrames.containsKey(a3.occurrence))
        // Opus may configure the successor (and play its first buffer) before the successor's offset
        // (ID3). After a late remap that configure is the successor's, not a duplicate: its gain (-6 dB) applies.
        val reversed = run("Opus: successor configure before its offset after a late remap", 2 * 1024, afterLoad = true,
            mime = MimeTypes.AUDIO_OPUS) { sink, buffers, st ->
            sink.enable(st, 0); sink.configure(config(1)); buffers(2)
            sink.configure(config(1)); buffers(1)
            sink.stream(st, 46_440, 1); buffers(1)
        }
        assertTrue("The Opus successor was swallowed as a duplicate", reversed.encoderDelayFrames.containsKey(b.occurrence))
        assertEquals("The successor's gain", 500, lastSample)
        // gp-1c: the same request as a non-AAC decoder's format repetition would be. Bounded to measured decoder
        // behaviour (only c2.android.aac.decoder repeats its format), it is taken as the successor: -6 dB from here.
        val repetition = run("non-AAC: identical successor-labelled configure without an offset", 1024 + 0 + 1024, afterLoad = true,
            mime = MimeTypes.AUDIO_OPUS) { sink, buffers, st ->
            sink.enable(st, 0); sink.configure(config(1)); buffers(2)
            sink.configure(config(1)); buffers(2)
        }
        assertTrue(repetition.encoderDelayFrames.containsKey(b.occurrence))
        assertEquals("Taken as the successor (documented bound)", 500, lastSample)
        // A renderer switch also resets the sink, but mid-playlist: its configure names the right period.
        val switched = run("first configure after a renderer switch", 1024) { sink, buffers, _ ->
            sink.setOutputStreamOffsetUs(0); sink.configure(config(1)); buffers(2)
        }
        assertFalse("A renderer switch was attributed to the first item", switched.encoderDelayFrames.containsKey(a.occurrence))
        assertTrue(switched.encoderDelayFrames.containsKey(b.occurrence))
    }

    /** ID2-5556: a decoder's metadata-only output format change re-configures the sink with the same PCM format. */
    @Test fun identicalSinkReconfigurationDoesNotTrimEncoderDelayAgain() {
        val capture = Capture()
        val item = EngineItem(OccurrenceId(), TrackSource.CachedFile("synthetic.m4a"), 0.0)
        val media = MediaItem.Builder().setUri("segno://synthetic").setTag(item).build()
        val timeline = androidx.media3.exoplayer.source.SinglePeriodTimeline(2_100_000L, true, false, false, null, media)
        val format = androidx.media3.common.Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setPcmEncoding(C.ENCODING_PCM_16BIT).setChannelCount(2).setSampleRate(44_100).setEncoderDelay(1024).build()
        val config = androidx.media3.exoplayer.audio.AudioSink.AudioSinkConfig.Builder(format).setTimeline(timeline)
            .setMediaPeriodId(androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0))).build()
        main {
            val state = ItemAudioState()
            val sink = ItemAudioSink(androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf(ItemAudioProcessor(state), TeeAudioProcessor(capture))).build(), state)
            try {
                sink.configure(config)
                for (i in 0 until 4) {
                    // c2.android.aac.decoder reports aac-target-ref-level 64 -> 96 a few buffers in.
                    if (i == 2) sink.configure(config)
                    val buffer = ByteBuffer.allocateDirect(1024 * 4).order(ByteOrder.nativeOrder())
                    var attempts = 0
                    while (!sink.handleBuffer(buffer, i * 23_220L, 1)) {
                        assertTrue("Sink did not accept buffer $i", ++attempts < 100)
                        Thread.sleep(5)
                    }
                }
            } finally {
                sink.reset(); sink.release()
            }
        }
        assertEquals("Only the first block is encoder delay", 3 * 1024, capture.framesCaptured)
    }
}
