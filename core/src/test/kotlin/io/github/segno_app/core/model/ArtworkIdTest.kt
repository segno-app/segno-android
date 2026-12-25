package io.github.segno_app.core.model

import org.junit.Assert.*
import org.junit.Test

/** AV-4: only real cover ids are ever requested; an album without a Segno cover gets our own picture. */
class ArtworkIdTest {
    @Test fun albumCoverKeyIsSegnosCoverId() {
        assertEquals("cv_1", Album("al_1", "A", coverId = "cv_1").artworkId)
        assertNull("no cover: our own picture", Album("al_1", "A").artworkId)
    }

    /** An album row and the rows of its songs ask for the same picture with the same key. */
    @Test fun albumRowAndSongRowShareOneKey() {
        val album = Album("al_1", "A", coverId = "cv_1")
        val song = Song("s1", "S", albumId = "al_1", coverId = "cv_1")
        assertEquals(album.artworkId, song.albumArtworkId)
        assertEquals("an album made from a song (Go to album, playlist album menu) keeps Segno's cover id, not the album id",
            "cv_1", Album("al_1", "A", coverId = song.albumArtworkId).artworkId)
    }

    @Test fun songOfAnAlbumWithoutArtHasNoId() {
        val song = Song("s1", "S", albumId = "al_1", coverId = "cv_1")
        assertEquals("cv_1", song.albumArtworkId)
        assertNull("not the album id either", Song("s1", "S", albumId = "al_1").albumArtworkId)
    }
}
