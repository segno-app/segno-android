package io.github.segno_app.android.ui.player

import io.github.segno_app.core.connect.EndOfQueue
import org.junit.Assert.assertEquals
import org.junit.Test

/** On the last song the Up next card names the DJ Segno continues with (§7.9.12 `endOfQueue`). */
class UpNextTextTest {
    private val liked = EndOfQueue("liked", "Liked")

    @Test fun notTheLastSongShowsTheNextTitle() {
        assertEquals("Blue in Green", upNextText("Blue in Green", liked, connectActive = true))
    }

    @Test fun lastSongWithNothingFollowingIsTheEnd() {
        assertEquals("End of queue", upNextText(null, null, connectActive = true))
    }

    @Test fun lastSongWithAStationFollowingNamesTheDj() {
        assertEquals("DJ · Liked", upNextText(null, liked, connectActive = true))
        assertEquals("no name: the word alone", "DJ", upNextText(null, EndOfQueue("liked", null), connectActive = true))
        assertEquals("blank name: the word alone", "DJ", upNextText(null, EndOfQueue("liked", " "), connectActive = true))
    }

    @Test fun offlineTheLiveViewIsNotThisQueue() {
        assertEquals("End of queue", upNextText(null, liked, connectActive = false))
        assertEquals("End of queue", upNextText(null, null, connectActive = false, stationPlaying = "Liked"))
    }

    /** The station queue is live (endOfQueue null) while the holder still sits on the last song. */
    @Test fun stationLiveBeforeItsSongsArriveKeepsTheDj() {
        assertEquals("DJ · Liked", upNextText(null, null, connectActive = true, stationPlaying = "Liked"))
        assertEquals("a station queue's next song wins", "Kind of Blue", upNextText("Kind of Blue", null, connectActive = true, stationPlaying = "Liked"))
    }
}
