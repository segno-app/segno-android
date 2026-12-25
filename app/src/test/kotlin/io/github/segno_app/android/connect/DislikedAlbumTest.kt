package io.github.segno_app.android.connect

import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.queues.QueueNow
import org.junit.Assert.assertEquals
import org.junit.Test

/** N5: the dislike names the album playing here (the engine's entry), Segno's `now` only while following another device. */
class DislikedAlbumTest {
    /** At the album boundary: the engine already plays B, Segno's `now` still says A (~100 ms behind). */
    private val nowA = QueueNow(songId = "so_a9", albumId = "al_a", albumName = "Album A")
    private val engineB = QueueEntry("so_b1", album = "Album B", albumId = "al_b")

    @Test fun theHolderDislikesTheEnginesAlbumAndTheNoticeNamesIt() {
        assertEquals("al_b" to "Album B", dislikedAlbum(following = false, now = nowA, entry = engineB))
    }

    @Test fun followingAnotherDeviceReadsSegnosNow() {
        assertEquals("al_a" to "Album A", dislikedAlbum(following = true, now = nowA, entry = engineB))
        // A viewer's engine is empty: `now` alone.
        assertEquals("al_a" to "Album A", dislikedAlbum(following = true, now = nowA, entry = null))
    }

    /** Holding with no engine entry yet: no album id, so ConnectPlayback sends no dislike (the Mac's guard). */
    @Test fun theHolderWithoutAnEntryHasNoAlbum() {
        assertEquals(null to "", dislikedAlbum(following = false, now = nowA, entry = null))
    }

    /** Following, but `now` names no album: no album, never the engine's (a viewer's paused offline queue). */
    @Test fun followingWithoutAnAlbumInNowHasNoAlbum() {
        assertEquals(null to "", dislikedAlbum(following = true, now = QueueNow(songId = "so_x"), entry = engineB))
        assertEquals(null to "", dislikedAlbum(following = true, now = null, entry = engineB))
    }
}
