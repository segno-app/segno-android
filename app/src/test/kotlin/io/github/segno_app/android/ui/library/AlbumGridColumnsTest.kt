package io.github.segno_app.android.ui.library

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

/** wide-layouts §6: the Albums grid's columns by content width (window less margins and insets). */
class AlbumGridColumnsTest {
    @Test fun normalFitsTilesOfAtMost200() {
        assertEquals(2, albumGridColumns(380.dp, dense = false)) // today's phone, 412 wide: 2 at 184
        assertEquals(5, albumGridColumns(867.dp, dense = false)) // phone landscape: 5 at 163
        assertEquals(4, albumGridColumns(792.dp, dense = false)) // 4 at 189
        assertEquals(4, albumGridColumns(752.dp, dense = false)) // 4 at 179
        assertEquals(6, albumGridColumns(1232.dp, dense = false)) // tablet landscape: 6 at 195
        assertEquals(2, albumGridColumns(200.dp, dense = false)) // never fewer than 2
    }

    @Test fun denseFitsTilesOfAtMost128() {
        assertEquals(3, albumGridColumns(380.dp, dense = true)) // today's phone: 3 at 121
        assertEquals(7, albumGridColumns(867.dp, dense = true))
        assertEquals(10, albumGridColumns(1232.dp, dense = true)) // 10 at 116
        assertEquals(3, albumGridColumns(200.dp, dense = true)) // never fewer than 3
    }
}
