package io.github.segno_app.android.playback

import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** AV-4: the cover id a queue item carries never falls back to an id that fetches the server's "no artwork" placeholder. */
class QueueCoverArtIdTest {
    private val song = Song("s1", "Song", albumId = "al-1", coverId = "cv-1")

    @Test fun albumWithArtDecides() {
        assertEquals("cv-2", QueueMediaItems.coverArtId(song, Album("al-1", "A", coverId = "cv-2")))
    }

    @Test fun knownAlbumWithoutArtGivesNoIdNotTheSongsOwn() {
        assertNull(QueueMediaItems.coverArtId(song, Album("al-1", "A")))
    }

    @Test fun withoutAnAlbumTheSongDecides() {
        assertEquals("cv-1", QueueMediaItems.coverArtId(song, null))
        assertNull(QueueMediaItems.coverArtId(song.copy(coverId = null), null))
    }
}
