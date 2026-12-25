package io.github.segno_app.android.playback

import org.junit.Assert.assertEquals
import org.junit.Test

/** The car gets dislike and Skip album as custom commands only while a station plays; a plain queue keeps the standard transport. */
class StationButtonsTest {
    @Test fun customCommandsOnlyDuringAStation() {
        assertEquals(emptySet<String>(), stationButtonActions(station = null))
        assertEquals(setOf(DISLIKE_ALBUM, SKIP_ALBUM), stationButtonActions(station = "calm"))
        assertEquals(setOf(DISLIKE_ALBUM, SKIP_ALBUM), stationButtonActions(station = "liked"))
    }

    @Test fun theCommandIdsAreDistinct() {
        assertEquals(5, setOf(START_STATION, SKIP_ALBUM, DISLIKE_ALBUM, UNDO_DISLIKE, SHUFFLE_REMAINING).size)
    }
}
