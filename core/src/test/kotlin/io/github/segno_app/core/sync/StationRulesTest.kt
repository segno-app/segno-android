package io.github.segno_app.core.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BP-CONN-40: Shuffle and Repeat stay off during a station; the queue's edits are not checked here. */
class StationRulesTest {
    @Test fun shuffleAndRepeatStayOffDuringAStationOnly() {
        for (edit in StationRules.Edit.entries) {
            assertFalse("$edit during a station", StationRules.allows(edit, stationFeeds = true))
            assertTrue("$edit on a plain queue", StationRules.allows(edit, stationFeeds = false))
        }
    }
}
