package io.github.segno_app.android.playback

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * wide-layouts §2: `SegnoPlayer.handleSetMediaItems`'s start under Connect. The player itself needs a Looper (no JVM
 * harness here), so its two pure steps are tested: Media3's start ([mediaItemsStart]) and the live `load` it sends
 * ([liveLoad], [sentPositionMs]). The KEEP_QUEUE check before them reads a Bundle (android.jar stub): not covered here.
 */
class ContinueLoadTest {
    @Test fun anUnsetOrZeroStartIsTheFirstSongAtZero() {
        assertEquals(0 to 0L, mediaItemsStart(C.INDEX_UNSET, C.TIME_UNSET))
        assertEquals(2 to 0L, mediaItemsStart(2, 0))
        assertEquals(2 to 0L, mediaItemsStart(2, -5))
        assertNull("no positionMs on the wire", liveLoad(listOf("a"), 0, C.TIME_UNSET, null) { _, _ -> }.sentPositionMs)
        assertNull(liveLoad(listOf("a"), 0, 0, null) { _, _ -> }.sentPositionMs)
    }

    @Test fun continuesStartGoesToSegnoAndToTheOfflineFallback() {
        var offline: Pair<Int, Long>? = null
        val load = liveLoad(listOf("s1", "s2", "s3"), 2, 69_000, "Album") { index, position -> offline = index to position }
        assertEquals(LiveAction.Load(listOf("s1", "s2", "s3"), 2, "Album", 69_000, load.offline), load)
        assertEquals(69_000L, load.sentPositionMs)
        load.offline!!.invoke()
        assertEquals("no answer from Segno: the same place here", 2 to 69_000L, offline)
    }

    /** A playlist's own list goes to Segno as that playlist (its name on the queue), from the tap. */
    @Test fun aPlaylistStartNamesThePlaylist() {
        val load = liveLoad(listOf("s1", "s2"), 1, 0, "80s pop", "pl_1") { _, _ -> }
        assertEquals("pl_1", load.playlistId)
        assertEquals(1, load.index)
        assertEquals("80s pop", load.name)
        assertNull(liveLoad(listOf("s1"), 0, 0, "80s pop") { _, _ -> }.playlistId)
    }
}
