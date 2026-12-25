package io.github.segno_app.android.ui.player

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ADR-015 §9: Now Playing's stars come from the index
 * (`IndexDao.albumRating`) whenever it knows the album, an un-rated 0 included; the queue item's snapshot only for an
 * album the index does not know (or a failed read). Never a server read.
 */
class AlbumRatingTest {
    @Test fun theIndexWinsOverTheQueueItemsSnapshot() = runBlocking {
        val asked = mutableListOf<String>()
        assertEquals(5, albumRatingOf("al_1", known = 3) { asked += it; 5 })
        assertEquals(4, albumRatingOf("al_1", known = null) { 4 })
        assertEquals(listOf("al_1"), asked)
    }

    @Test fun anUnRatedAlbumInTheIndexShowsZeroNotTheStaleStars() = runBlocking {
        assertEquals(0, albumRatingOf("al_1", known = 4) { 0 })
    }

    @Test fun anAlbumTheIndexDoesNotKnowOrAFailedReadShowsTheItemsRatingElseZero() = runBlocking {
        assertEquals(3, albumRatingOf("al_x", known = 3) { null })
        assertEquals(0, albumRatingOf("al_x", known = null) { null })
        assertEquals(3, albumRatingOf("al_x", known = 3) { throw java.io.IOException("closed store") })
        assertEquals(0, albumRatingOf("al_x", known = null) { throw java.io.IOException("closed store") })
    }
}
