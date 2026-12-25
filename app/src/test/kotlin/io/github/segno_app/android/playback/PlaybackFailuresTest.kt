package io.github.segno_app.android.playback

import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.decoder.DecoderException
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import io.github.segno_app.core.playback.PlaybackFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@UnstableApi
class PlaybackFailuresTest {
    // Media3 declares the Uri non-null; reflection supplies null without the Android runtime.
    private fun unrecognized() = UnrecognizedInputFormatException::class.java
        .getConstructor(String::class.java, android.net.Uri::class.java).newInstance("unknown", null)
    @Test fun parserAndDecoderFailuresAreDecodeBeforeTransportClassification() {
        assertEquals(PlaybackFailure.Decode, playbackFailure(ParserException.createForMalformedContainer("corrupt", null)))
        assertEquals(PlaybackFailure.Decode, playbackFailure(unrecognized()))
        assertEquals(PlaybackFailure.Decode, playbackFailure(IOException("load", ParserException.createForUnsupportedContainerFeature("x"))))
        assertEquals(PlaybackFailure.Decode, playbackFailure(RuntimeException(DecoderException("codec"))))
        assertEquals(PlaybackFailure.Network, playbackFailure(RuntimeException(java.net.SocketTimeoutException("slow"))))
        assertEquals(PlaybackFailure.Network, playbackFailure(IOException("reset")))
        assertEquals(PlaybackFailure.Unknown, playbackFailure(FileDataSource.FileDataSourceException(IOException("gone"), 2005)))
        assertEquals(PlaybackFailure.Unknown, playbackFailure(IllegalStateException("other")))
    }

    /** WF-3a: only parser/format failures can be a cut-off start; decoder, transport and cache-read failures are not. */
    @Test fun parserFailuresAreMarkedAsPossibleCutOffStarts() {
        assertTrue(isParserFailure(ParserException.createForMalformedContainer("cut", null)))
        assertTrue(isParserFailure(unrecognized()))
        assertTrue(isParserFailure(IOException("load", ParserException.createForUnsupportedContainerFeature("x"))))
        assertFalse(isParserFailure(RuntimeException(DecoderException("codec"))))
        assertFalse(isParserFailure(IOException("reset")))
    }

    // A DataSpec needs a real Uri, which the JVM's android.jar cannot make: an uninitialised one stands in (only the
    // status is read).
    private fun status(code: Int): HttpDataSource.InvalidResponseCodeException {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val spec = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, DataSpec::class.java) as DataSpec
        return HttpDataSource.InvalidResponseCodeException(code, null, null, emptyMap(), spec, ByteArray(0))
    }

    /**
     * Only a `401` is a sign-in failure. A `403` (`forbidden`: the token is valid,
     * this song is not allowed) is a plain HTTP failure, so nothing treats it as a reason to sign out.
     */
    @Test fun only401IsUnauthorizedAnd403IsAPlainFailure() {
        assertEquals(PlaybackFailure.Unauthorized, playbackFailure(RuntimeException(status(401))))
        assertEquals(PlaybackFailure.Http(403), playbackFailure(RuntimeException(status(403))))
        assertEquals(PlaybackFailure.NotFound, playbackFailure(RuntimeException(status(404))))
    }
}
