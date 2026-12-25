package io.github.segno_app.android.ui.stations

import io.github.segno_app.core.sync.StationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What a station command's result says on Now Playing. */
class StationMessageTest {
    @Test fun aDoneSkipSaysNothingAFailedOneSaysSo() {
        // As on the Mac: Skip album going through shows nothing.
        assertNull(stationMessage(StationResult.Skipped))
        assertEquals("Could not skip album", stationMessage(StationResult.CouldNotSkip))
    }
}
