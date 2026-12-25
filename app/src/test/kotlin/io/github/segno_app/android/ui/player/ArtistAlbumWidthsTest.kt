package io.github.segno_app.android.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArtistAlbumWidthsTest {
    @Test fun fittingNamesKeepTheirNaturalWidth() = assertEquals(100 to 150, artistAlbumWidths(100, 150, 400))
    @Test fun shortArtistLongAlbumGivesTheAlbumTheRest() = assertEquals(100 to 300, artistAlbumWidths(100, 900, 400))
    @Test fun longArtistShortAlbumGivesTheArtistWhatTheAlbumDoesNotNeed() = assertEquals(340 to 60, artistAlbumWidths(900, 60, 400))
    @Test fun bothLongCapsTheArtistAtFiftyFivePercent() = assertEquals(220 to 180, artistAlbumWidths(900, 900, 400))
    @Test fun artistJustAboveTheCapKeepsItsNaturalWidthWhenTheAlbumIsLong() = assertEquals(210 to 190, artistAlbumWidths(210, 900, 400))
    @Test fun noRoomNeverGoesNegative() = assertEquals(0 to 0, artistAlbumWidths(50, 50, 0))
    /** The split stage (Now Playing header spec, the Mac's minimumAlbumCut): the artist keeps its width, the album is cut first. */
    @Test fun theSplitStageCutsTheAlbumFirstDownToItsMinimum() {
        assertEquals(300 to 100, artistAlbumWidths(300, 900, 400, minAlbum = 80))
        assertEquals(320 to 80, artistAlbumWidths(320, 900, 400, minAlbum = 80))
        assertEquals(100 to 150, artistAlbumWidths(100, 150, 400, minAlbum = 80))
        // A short album that fits whole stays, even under the minimum.
        assertEquals(330 to 60, artistAlbumWidths(330, 60, 400, minAlbum = 80))
    }
    /** Less than the minimum album (or a long artist credit): the artist alone, never "Artist · " with nothing after. */
    @Test fun theSplitStageShowsTheArtistAloneBelowTheMinimumAlbum() {
        assertNull(artistAlbumWidths(321, 900, 400, minAlbum = 80))
        assertNull(artistAlbumWidths(900, 900, 400, minAlbum = 80))
        assertNull(artistAlbumWidths(350, 60, 400, minAlbum = 80))
    }
}
