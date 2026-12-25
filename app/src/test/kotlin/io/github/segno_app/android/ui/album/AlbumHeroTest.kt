package io.github.segno_app.android.ui.album

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

/** Phone portrait's album hero: title block over the sleeve's foot when the sleeve fills the column, below it when narrower. */
class AlbumHeroTest {
    @Test fun aPhoneInPortraitKeepsTheBlockOnTheSleevesFoot() {
        val hero = albumHero(412.dp, 915.dp, 74.dp)
        assertEquals(412.dp, hero.sleeve)
        assertEquals(375.dp, hero.textTop) // 412 − 74 / 2
        assertEquals(380.dp, hero.playTop) // 412 − 32
    }

    @Test fun aNarrowSleeveHasTheBlockAndPlayBelowIt() {
        val hero = albumHero(412.dp, 412.dp, 74.dp) // split screen, a short window: sleeve 247
        assertEquals(247.2.dp.value, hero.sleeve.value, .01f)
        assertEquals(247.2f + 16, hero.textTop.value, .01f) // 16 under the cover
        assertEquals(247.2f + 16 + 37 - 32, hero.playTop.value, .01f) // centred on the block
    }

    @Test fun aShortBlockStillKeepsPlayOffTheCover() {
        val hero = albumHero(560.dp, 800.dp, 50.dp) // sleeve 480 in a 560 column, block shorter than Play
        assertEquals(496.dp, hero.playTop)
        assertEquals(503.dp, hero.textTop) // centred on Play
    }

    /** A11Y-1: the artist link's 48 dp hit area reaches up into the title row, never above the block. */
    @Test fun artistHitAreaReachesUpIntoTheTitleRowOnly() {
        assertEquals(25.5f, artistHitUp(21.dp, 34.dp).value, 0.001f) // 48 - 21 - 1.5
        assertEquals(34f, artistHitUp(2.dp, 34.dp).value, 0f) // never above the block
        assertEquals(0f, artistHitUp(60.dp, 34.dp).value, 0f)
    }
}
