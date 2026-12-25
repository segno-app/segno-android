package io.github.segno_app.android.playback

import io.github.segno_app.core.playback.StreamFormat
import io.github.segno_app.core.playback.TrackSource
import io.github.segno_app.core.segno.MediaFeatures
import io.github.segno_app.core.segno.MediaRequest
import io.github.segno_app.core.segno.MediaRequests
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/**
 * The service's engine seam forwards every member of whatever seam the session installed, also
 * one installed after the engine was built. PlaybackService builds its engine with [PlaybackDependencies.newEngine],
 * which uses this seam; Mp2bOffsetResumeDeviceTest plays through that engine.
 */
class EngineStreamsWiringTest {
    private val installed = PlaybackDependencies.media
    @After fun restore() { PlaybackDependencies.media = installed }

    private class Asked(val source: TrackSource.Remote) : RuntimeException()
    private fun session(features: MediaFeatures?) = object : MediaRequests {
        var unauthorized = 0
        override fun stream(source: TrackSource.Remote): MediaRequest = throw Asked(source)
        override fun download(songId: String, format: StreamFormat) = MediaRequest("http://synthetic.invalid/$songId", emptyMap())
        override fun features() = features
        override fun contentHash(songId: String) = "h-$songId"
        override fun unauthorized() { unauthorized++ }
    }

    @Test fun theEngineSeamForwardsTheFeaturesOfTheCurrentSession() {
        val engine = PlaybackDependencies.engineMedia
        assertNull("no session: nothing is known", engine.features())
        val opus = MediaFeatures(mapOf("transcode" to 1), listOf("opus"))
        PlaybackDependencies.media = session(opus)
        assertEquals(opus, engine.features())
        PlaybackDependencies.media = session(null)
        assertNull(engine.features())
    }

    @Test fun withoutASessionNothingIsRequested() {
        assertThrows(java.io.IOException::class.java) { PlaybackDependencies.engineMedia.stream(TrackSource.Remote("s", StreamFormat.RAW)) }
    }

    @Test fun theEngineSeamForwardsEveryMember() {
        val installed = session(null)
        PlaybackDependencies.media = installed
        val source = TrackSource.Remote("song", StreamFormat.OPUS_128, offsetMs = 8_250)
        val asked = assertThrows(Asked::class.java) { PlaybackDependencies.engineMedia.stream(source) }
        assertEquals(source, asked.source)
        assertEquals("http://synthetic.invalid/song", PlaybackDependencies.engineMedia.download("song", StreamFormat.RAW).url)
        assertEquals("h-song", PlaybackDependencies.engineMedia.contentHash("song"))
        PlaybackDependencies.engineMedia.unauthorized()
        assertEquals(1, installed.unauthorized)
    }
}
