package io.github.segno_app.android.ui.common

import io.github.segno_app.android.ui.library.searchedText
import org.junit.Assert.*
import org.junit.Test

/** A11Y-1: the pure parts of the shared accessibility helpers. */
class AccessibilityTest {
    @Test fun itemLabelDropsBlanksInOrder() {
        assertEquals("Low Tide Engine, Halden Grey, Rated 3 of 5", itemLabel("Low Tide Engine", null, "Halden Grey", " ", "Rated 3 of 5"))
    }

    @Test fun ratingIsSaidAsANumber() {
        assertEquals("Not rated", ratingState(0))
        assertEquals("3 of 5 stars", ratingState(3))
        assertEquals("Rated 4 of 5", albumCellState(4))
        assertNull(albumCellState(0))
    }

    @Test fun spokenDurations() {
        assertEquals("46 seconds", spokenDuration(46))
        assertEquals("1 minute", spokenDuration(60))
        assertEquals("3 minutes 46 seconds", spokenDuration(226))
        assertEquals("1 hour 2 minutes 1 second", spokenDuration(3721))
        assertEquals("0 seconds", spokenDuration(0))
        assertNull(spokenDuration(null))
        assertNull(spokenDuration(-1))
    }

    /** NF-2: a cursor or composition change in the search field is no new search (no second count said). */
    @Test fun aCursorOnlyChangeDoesNotSearch() {
        val typed = androidx.compose.ui.text.input.TextFieldValue("Halden", androidx.compose.ui.text.TextRange(6))
        assertNull(searchedText(typed, typed.copy(selection = androidx.compose.ui.text.TextRange(2))))
        assertNull(searchedText(typed, typed.copy(composition = androidx.compose.ui.text.TextRange(0, 6))))
        assertNull(searchedText(typed, typed.copy(selection = androidx.compose.ui.text.TextRange(0, 6), composition = null)))
        assertEquals("Halde", searchedText(typed, androidx.compose.ui.text.input.TextFieldValue("Halde")))
        assertEquals("", searchedText(typed, androidx.compose.ui.text.input.TextFieldValue("")))
    }
}
