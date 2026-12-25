package io.github.segno_app.android.ui.common

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

/** PF-9b: the rating badge's size table (design lead brief). */
class BadgeSizeTest {
    @Test fun sizesFollowTheBrief() {
        assertEquals(listOf(22.dp, 18.dp, 14.dp), BadgeSize.entries.map { it.height })
        assertEquals(listOf(12f, 10.5f, 9f), BadgeSize.entries.map { it.textSp })
        assertEquals(listOf(10.dp, 9.dp, 7.dp), BadgeSize.entries.map { it.star })
        assertEquals(listOf(7.dp, 5.dp, 3.dp), BadgeSize.entries.map { it.inset })
        assertEquals(7.dp, BadgeSize.Small.radius)
    }

}
