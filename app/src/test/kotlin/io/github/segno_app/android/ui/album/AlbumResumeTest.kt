package io.github.segno_app.android.ui.album

import io.github.segno_app.android.ui.offline.PhonePick
import io.github.segno_app.android.ui.offline.pickOnPhone
import io.github.segno_app.core.model.AlbumResume
import io.github.segno_app.core.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One rule for Resume album on the album page (wide-layouts §2: Continue and the resume row) and in the album ⋮ sheet. */
class AlbumResumeTest {
    private val songs = listOf("s1", "s2", "s3", "s4", "s5")

    @Test fun resumableAlbumResumesAtItsTrack() {
        assertEquals(4, albumResumeIndex(songs, "s5", currentMediaId = null, here = null))
        assertEquals(1, albumResumeIndex(songs, "s2", currentMediaId = "song/other", here = null))
    }

    @Test fun noResumePointOrUnknownTrackIsNotResumable() {
        assertEquals(-1, albumResumeIndex(songs, null, null, null))
        assertEquals(-1, albumResumeIndex(songs, "gone", null, null))
        assertEquals(-1, albumResumeIndex(emptyList(), "s5", null, null))
    }

    @Test fun theAlbumNowPlayingIsNotResumable() {
        assertEquals(-1, albumResumeIndex(songs, "s5", currentMediaId = "song/s2", here = null))
    }

    @Test fun offlineOnlyWhenTheResumeTrackIsOnThePhone() {
        assertEquals(-1, albumResumeIndex(songs, "s5", null, here = { it == "s1" }))
        assertEquals(4, albumResumeIndex(songs, "s5", null, here = { it == "s5" }))
    }

    // ---- wide-layouts §2: Continue, the resume row and where Continue starts ----

    private fun tracks(vararg ids: String) = ids.map { Song(it, "Song $it") }

    /** "Start at the saved position": Continue starts the resume song at its point, not at 0:00 as before. */
    @Test fun continueStartsTheResumeSongAtItsSavedPosition() {
        val album = tracks("s1", "s2", "s3", "s4")
        assertEquals(69_000L, albumResumeStartMs(PhonePick(album, 2, 0), "s3", 69_000))
        assertEquals("a negative point is clamped", 0L, albumResumeStartMs(PhonePick(album, 2, 0), "s3", -5))
    }

    /** Offline the pick moves on when the resume track left the phone: that other song starts at 0:00, not mid-song. */
    @Test fun anotherStartSongStartsAtZero() {
        val pick = pickOnPhone(tracks("s1", "s2", "s3", "s4"), 2) { it.id != "s3" }
        assertEquals("s4", pick.items[pick.start].id)
        assertEquals(0L, albumResumeStartMs(pick, "s3", 69_000))
    }

    @Test fun theResumeRowSaysWhereInTheSongItStopped() {
        assertEquals("1:09 of 5:01", resumeRowTime(69_000, 301_000))
        assertEquals("1:09 of 5:01", resumeRowTime(69_999, 301_000))
        assertNull("at 0:00 the row shows its plain duration", resumeRowTime(0, 301_000))
        assertNull("below a second: as 0:00", resumeRowTime(999, 301_000))
        assertEquals("1 second is shown", "0:01 of 5:01", resumeRowTime(1_000, 301_000))
        assertNull("no song length: plain duration", resumeRowTime(69_000, 0))
        assertEquals("1 minute 9 seconds of 5 minutes 1 second, paused here", resumeRowSpoken(69_000, 301_000))
        assertEquals("0 seconds of 5 minutes 1 second, paused here", resumeRowSpoken(-5, 301_000))
    }

    /** One rule for the page (Continue) and the ⋮ sheet (Resume album, "Play from start"): a point past the very start. */
    @Test fun continueNeedsAPointPastTheAlbumsStart() {
        val later = AlbumResume("s3", 2, 0, 301_000)
        assertEquals(later, continuePoint(later, 2, 11))
        assertNull("song 1 at 0:00: plain Play, no Resume in the sheet", continuePoint(AlbumResume("s1", 0, 0, 301_000), 0, 11))
        assertNull("albumResumeIndex found nothing (playing, missing offline, unknown song)", continuePoint(later, -1, 11))
        assertNull(continuePoint(null, 2, 11))
    }

    @Test fun continueTellsTalkBackWhereItContinues() {
        assertEquals("Continue album, song 3, Rope Bridge, at 1 minute 9 seconds", continueDescription(3, "Rope Bridge", 69_000))
        assertEquals("at a song boundary no time", "Continue album, song 3, Rope Bridge", continueDescription(3, "Rope Bridge", 0))
        assertEquals("below a second, as the row", "Continue album, song 3, Rope Bridge", continueDescription(3, "Rope Bridge", 999))
    }

    /** The ring's number is the cover pie's ([AlbumResume.fraction]): whole songs before the point plus the part of this one. */
    @Test fun theRingFillsAsTheCoverPie() {
        assertEquals(0.2027f, AlbumResume("s3", 2, 69_000, 301_000).fraction(11), 0.001f)
        assertEquals("song 1 at 0:00: plain Play", 0f, AlbumResume("s1", 0, 0, 301_000).fraction(11), 0f)
        assertTrue("song 3 at 0:00: still Continue", AlbumResume("s3", 2, 0, 301_000).fraction(11) > 0f)
    }
}
