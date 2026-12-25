package io.github.segno_app.android.ui.album

import io.github.segno_app.android.ui.offline.ScrollAnchor
import io.github.segno_app.core.library.AlbumSections
import io.github.segno_app.core.model.Song
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The album page's phone/live cross-fade keeps the visible track by key, not by index. wide-layouts §2: the
 * resume card is gone (the resume song's own row carries the point), so the list is the header, then the rows.
 */
class AlbumAnchorTest {
    private fun rows(vararg ids: String, discs: Map<String, Int> = emptyMap()) =
        AlbumSections.rows(ids.mapIndexed { i, id -> Song(id, "t", track = i + 1, discNumber = discs[id]) })
    private fun anchor(keys: List<Any>, index: Int, offset: Int) = ScrollAnchor().also { it.keys = keys; it.index = index; it.offset = offset }

    @Test fun goingOfflineWithFewerTracksKeepsTheSameTrack() {
        // Online: header, a..e (c at index 3). Offline: b isn't on the phone, so c moves up to 2.
        val offline = rows("a", "c", "d", "e")
        val start = anchor(listOf("c", "d", "e"), 3, 30).start { albumListIndex(offline, key = it) }
        assertEquals(2 to 30, start)
    }

    @Test fun comingBackOnlineKeepsTheSameTrack() {
        val online = rows("a", "b", "c", "d", "e")
        val start = anchor(listOf("c", "d"), 2, 5).start { albumListIndex(online, key = it) }
        assertEquals(3 to 5, start)
    }

    @Test fun aTrackThePhoneLacksFallsToTheNextOneInView() {
        val offline = rows("a", "b", "d", "e")
        assertEquals(3 to 0, anchor(listOf("c", "d"), 4, 7).start { albumListIndex(offline, key = it) })
    }

    @Test fun theHeaderAndDiscHeadingsKeepTheirPlace() {
        val online = rows("a", "b", "c", discs = mapOf("a" to 1, "b" to 2, "c" to 2))
        // Rows: disc-1, a, disc-2, b, c.
        assertEquals(0 to 100, anchor(listOf("header", "disc-1"), 0, 100).start { albumListIndex(online, key = it) })
        assertEquals(3 to 12, anchor(listOf("disc-2", "b"), 3, 12).start { albumListIndex(online, key = it) })
        assertEquals("the old resume card's key is no item any more", null, albumListIndex(online, key = "resume"))
    }
}
