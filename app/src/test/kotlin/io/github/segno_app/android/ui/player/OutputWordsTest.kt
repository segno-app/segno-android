package io.github.segno_app.android.ui.player

import io.github.segno_app.core.connect.LiveSnapshot
import io.github.segno_app.core.connect.LiveState
import io.github.segno_app.core.connect.PlayTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The chip shows the playing file's format here (no network word), the other device's name elsewhere. */
class OutputWordsTest {
    private val here = LiveShown(LiveState(LiveSnapshot()), "me")
    private val mac = LiveShown(LiveState(LiveSnapshot(playTarget = PlayTarget("mac", "Mac", PlayTarget.LAST_PLAYER))), "me")

    @Test fun thisDeviceShowsTheFormatAlone() {
        assertEquals("FLAC 24/96", outputWords(here, "FLAC 24/96"))
    }

    @Test fun anotherDeviceShowsItsName() {
        assertEquals("Mac", outputWords(mac, "FLAC 24/96"))
    }

    @Test fun theCloudOnlyWhileThisDeviceStreams() {
        assertTrue(outputCloud(here, streaming = true))
        assertFalse(outputCloud(here, streaming = false))
        assertFalse("another device's chip has no cloud", outputCloud(mac, streaming = true))
    }
}
