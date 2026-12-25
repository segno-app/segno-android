package io.github.segno_app.android

import androidx.media3.common.util.UnstableApi
import io.github.segno_app.android.playback.*
import io.github.segno_app.core.playback.*
import io.github.segno_app.core.testing.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlin.math.*
import kotlinx.coroutines.flow.first

/** AAC/MP3/Vorbis playback (best effort) and Segno's ReplayGain at a gapless boundary. Shared helpers: [PlaybackTestBase]. */
@UnstableApi
class PlaybackFormatsDeviceTest : PlaybackTestBase() {
    /** AAC, MP3 and Vorbis play to the end with a track change; gapless is best effort for them. */
    @Test fun aacMp3AndVorbisPlayToTheEndWithATrackChange() {
        val failures = mutableListOf<String>()
        for (format in listOf("m4a", "mp3", "vorbis")) {
            try { verifyPlaysToTheEnd(format) } catch (e: AssertionError) { failures += "$format: ${e.message}" }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    /**
     * ADR-015 §7: the same boundary on Segno's values. The fake lists the §4.5 `replayGain` of track-1 and
     * track-2 (track -3/-9 dB, album -6 dB); the gains come from a real index sync of it ([SegnoMapping] through
     * [io.github.segno_app.core.segno.IndexReader]), not from the test, and none falls back to -9 dB.
     */
    @Test fun replayGainFromSegnoAtAGaplessBoundary() {
        FakeSegnoServer().use { server ->
            server.segnoMedia.replayGain = mapOf(
                "track-1" to """{"trackGainDb":-3.0,"trackPeak":0.9,"albumGainDb":-6.0,"albumPeak":0.95}""",
                "track-2" to """{"trackGainDb":-9.0,"trackPeak":0.8,"albumGainDb":-6.0,"albumPeak":0.95}""")
            val client = io.github.segno_app.core.segno.SegnoClient(server.baseUrl, null, okhttp3.OkHttpClient())
            val login = kotlinx.coroutines.runBlocking { client.login("synthetic", server.password,
                io.github.segno_app.core.segno.DeviceInfo("0d3c6a2e-1b4f-4c2a-9e7d-5f8a1b2c3d4e")) }
            val app = context.applicationContext as SegnoApp
            val store = app.newLibraryStore("sg3b-replaygain-" + System.nanoTime())
            try {
                val songs = kotlinx.coroutines.runBlocking {
                    assertTrue(io.github.segno_app.core.segno.LibrarySync(io.github.segno_app.core.segno.SegnoClient(server.baseUrl, login.token, okhttp3.OkHttpClient()), store, 500).run())
                    io.github.segno_app.core.segno.IndexReader(store).album("album-1").first { it != null }!!.songs
                }
                val gains = songs.take(2).map { it.replayGain }
                assertEquals(listOf(ReplayGainMetadata(-3.0, -6.0, 0.9, 0.95), ReplayGainMetadata(-9.0, -6.0, 0.8, 0.95)), gains)
                gainsAtABoundary { i -> gains[i] }
            } finally { store.close(); store.file.parentFile?.deleteRecursively() }
        }
    }

    /** [gain] of item 0 and 1: one album in order plays the album gain, two albums the track gains. */
    private fun gainsAtABoundary(gain: (Int) -> ReplayGainMetadata?) {
        for (sameAlbum in listOf(true, false)) {
            val capture = Capture()
            var engine: ExoAudioEngine? = null
            var controller: PlaybackController? = null
            val files = (1..2).map { i -> File(context.cacheDir, "rg-$i.flac").also {
                it.writeBytes(SyntheticLibrary.albums.first().tracks[i - 1].bytes("raw"))
            } }
            val entries = files.mapIndexed { i, file ->
                QueueEntry("track-${i + 1}", source = TrackSource.CachedFile(file.path), albumId = if (sameAlbum) "album" else "album-$i",
                    replayGain = gain(i))
            }
            try {
                main {
                    PlaybackDiagnostics.pcmTap = capture
                    PlaybackDiagnostics.audioDecoderInitialized = { capture.decoders += it }
                    engine = ExoAudioEngine(context, io.github.segno_app.core.testing.UrlMedia { error("Unexpected remote source") })
                    controller = PlaybackController(engine!!, replayGainEnabled = true).also { it.replaceQueue(entries) }
                }
                val deadline = android.os.SystemClock.elapsedRealtime() + 30_000
                while (controller!!.state.value.status != "Finished") {
                    assertTrue("Playback timed out", android.os.SystemClock.elapsedRealtime() < deadline); Thread.sleep(20)
                }
                val gains = (if (sameAlbum) listOf(-6.0, -6.0) else listOf(-3.0, -9.0)).map { 10.0.pow(it / 20) }
                verifyPcm("flac", capture, false, gains = gains, evidenceSuffix = if (sameAlbum) "-rg-album" else "-rg-track")
            } finally {
                main { controller?.release(); PlaybackDiagnostics.pcmTap = null; PlaybackDiagnostics.audioDecoderInitialized = null }
                files.forEach { it.delete() }
            }
        }
    }
}
