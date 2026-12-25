package io.github.segno_app.android.ui.shell

import io.github.segno_app.android.ui.startsAsPlaylist
import io.github.segno_app.core.model.Playlist
import io.github.segno_app.core.model.PlaylistPage
import io.github.segno_app.core.model.Song
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only a playlist's whole list in its order loads as the playlist. */
class StartsAsPlaylistTest {
    private fun song(id: String) = Song(id = id, title = id)
    private val songs = listOf(song("a"), song("b"), song("c"))
    private val page = PlaylistPage(Playlist("pl", "80s", songCount = 3), songs)

    @Test fun itsOwnOrderIsThePlaylist() = assertTrue(startsAsPlaylist(songs, page))
    @Test fun aShuffleIsNot() = assertFalse(startsAsPlaylist(songs.reversed(), page))
    @Test fun aPageMissingSongsIsNot() =
        assertFalse(startsAsPlaylist(songs.take(2), page.copy(songs = songs.take(2))))
}
