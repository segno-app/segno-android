package io.github.segno_app.android.ui.home

import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Home's lead tile: its "Last played" day for TalkBack (wide-layouts §6). The page dots are one a page ([ShelfPaging], HomeLayoutTest). */
class HomeHeadingTest {
    private val now = ZonedDateTime.of(2026, 12, 4, 12, 0, 0, 0, ZoneId.of("Europe/Berlin")) // a Friday
    private fun day(played: String?) = lastPlayedDay(played, now, Locale.ENGLISH)

    @Test fun lastPlayedSaysTodayYesterdayTheWeekdayOrTheDate() {
        assertEquals("Today", day("2026-12-04T08:00:00Z"))
        assertEquals("local midnight, not UTC's", "Today", day("2026-12-03T23:30:00Z"))
        assertEquals("Yesterday", day("2026-12-03T10:00:00Z"))
        assertEquals("Tue", day("2026-12-01T10:00:00Z"))
        assertEquals("Sat", day("2026-11-28T10:00:00Z"))
        assertEquals("a week ago is a date, not Friday", "27 Nov", day("2026-11-27T10:00:00Z"))
        assertEquals("20 Nov 2025", day("2025-11-20T10:00:00Z"))
        assertNull(day(null))
        assertNull(day("not a date"))
    }

    @Test fun talkBackReadsTheLeadsLastPlayedDay() {
        // No pill on the cover; its words keep the day.
        assertEquals("Last played · Yesterday", lastPlayedSaid(day("2026-12-03T10:00:00Z")))
        assertEquals("Last played · 27 Nov", lastPlayedSaid(day("2026-11-27T10:00:00Z")))
        assertEquals("Last played", lastPlayedSaid(day(null)))
    }
}
