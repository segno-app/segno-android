package io.github.segno_app.android.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The dislike's notice goes at the next track change, not at the dislike's own skip. */
class DislikeNoticeTest {
    @Test fun theDislikesOwnSkipAfterItsAnswerKeepsTheNoticeTheNextChangeEndsIt() {
        // Segno Connect: the answer comes first, the notice shows on the disliked song, then the skip arrives.
        val shown = DislikeNotice("e_colour")
        assertEquals(shown, shown.after("e_colour"))
        val skipped = shown.after("e_light")
        assertEquals(DislikeNotice("e_colour", "e_light"), skipped)
        assertEquals(skipped, skipped!!.after("e_light"))
        assertNull("a real track change", skipped.after("e_next"))
    }

    @Test fun aSkipBeforeTheAnswerIsTheDislikesOwnToo() {
        // The notice first sees the song the skip already started: it stays, and the next change ends it.
        val skipped = DislikeNotice("e_colour").after("e_light")!!
        assertNull(skipped.after("e_colour"))
    }
}
