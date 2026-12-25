package io.github.segno_app.android.connect

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

/** §7.9.7: when the paused queue held here (and its socket) ends: Segno's `resumeWindowEndsAt`, else the default. */
class WindowEndTest {
    private val pausedAt = Instant.parse("2026-11-23T18:00:00Z").toEpochMilli()
    private val tenMinutes = 10 * 60_000L

    @Test fun noWindowNamedIsTheDefaultAfterThePause() {
        assertEquals(pausedAt + tenMinutes, windowEnd(null, pausedAt, tenMinutes))
    }

    @Test fun segnosWindowOfThisPauseIsUsed() {
        assertEquals(pausedAt + 60_000, windowEnd("2026-11-23T18:01:00Z", pausedAt, tenMinutes))
    }

    @Test fun anOlderWindowOrAnUnreadableTimeIsTheDefault() {
        assertEquals("a window that ended before this pause", pausedAt + tenMinutes, windowEnd("2026-11-23T17:59:00Z", pausedAt, tenMinutes))
        assertEquals(pausedAt + tenMinutes, windowEnd("not a time", pausedAt, tenMinutes))
    }
}
