package io.github.segno_app.android.ui.menu

import io.github.segno_app.core.segno.ServerInfo
import io.github.segno_app.core.model.Playlist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-014 §6: the rating and playlist actions show once the server answered (`GET /server`, §3.6); a `readOnly` playlist
 * offers no edits.
 */
class WriteMenusTest {
    private val edits = setOf(MenuAction.ADD_TO_PLAYLIST, MenuAction.REMOVE_FROM_PLAYLIST, MenuAction.RENAME, MenuAction.DELETE)
    private val all = MenuWrites(ratings = true, playlistEdit = true)

    @Test fun theWritesFollowTheServersAnswer() {
        assertEquals(all, MenuWrites.of(ServerInfo("srv_1", "Synthetic")))
        assertEquals("before the server answered", MenuWrites(), MenuWrites.of(null))
    }

    @Test fun withBothFeaturesTheSheetsAreThePrePortOnes() {
        val album = ItemMenus.album(writes = all)
        assertTrue(album.rating)
        assertEquals(listOf(listOf(MenuAction.ADD_TO_PLAYLIST, MenuAction.KEEP_OFFLINE), listOf(MenuAction.GO_TO_ARTIST)), album.groups)
        assertEquals(listOf(MenuAction.PLAY_NEXT, MenuAction.ADD_TO_QUEUE, MenuAction.ADD_TO_PLAYLIST), ItemMenus.track(writes = all).buttons)
        assertEquals(MenuAction.REMOVE_FROM_PLAYLIST, ItemMenus.track(TrackMenuContext(removable = true), writes = all).all.last())
        assertEquals(listOf(listOf(MenuAction.PLAY_NEXT, MenuAction.KEEP_OFFLINE), listOf(MenuAction.RENAME, MenuAction.DELETE)),
            ItemMenus.playlist(writes = all).groups)
        assertEquals(listOf(listOf(MenuAction.RESUME, MenuAction.APPEND_REMAINING), listOf(MenuAction.ADD_TO_PLAYLIST, MenuAction.KEEP_OFFLINE)),
            ItemMenus.album(AlbumMenuContext(onArtistPage = true), resumable = true, writes = all).groups)
    }

    @Test fun ratingsAndPlaylistEditsFollowTheirOwnFeature() {
        val ratingsOnly = MenuWrites(ratings = true)
        assertTrue(ItemMenus.album(writes = ratingsOnly).rating)
        assertFalse(MenuAction.ADD_TO_PLAYLIST in ItemMenus.album(writes = ratingsOnly).all)
        val editsOnly = MenuWrites(playlistEdit = true)
        assertFalse(ItemMenus.album(writes = editsOnly).rating)
        assertTrue(MenuAction.ADD_TO_PLAYLIST in ItemMenus.album(writes = editsOnly).all)
        assertTrue(MenuAction.RENAME in ItemMenus.playlist(writes = editsOnly).all)
    }

    @Test fun withoutTheFeaturesNoSheetOffersARatingOrAPlaylistEdit() {
        val none = MenuWrites()
        val specs = listOf(
            ItemMenus.album(writes = none), ItemMenus.album(AlbumMenuContext(onArtistPage = true, compilation = true), resumable = true, writes = none),
            ItemMenus.track(writes = none), ItemMenus.track(TrackMenuContext(removable = true), writes = none),
            ItemMenus.playlist(writes = none), ItemMenus.playlist(PlaylistMenuContext(editable = true, shuffle = false), writes = none),
            ItemMenus.artist(),
        )
        for (spec in specs) {
            assertFalse("no stars row: $spec", spec.rating)
            assertEquals("no playlist edit: $spec", emptyList<MenuAction>(), spec.all.filter { it in edits })
        }
    }

    @Test fun aReadOnlyPlaylistOffersNoEdits() {
        val mine = Playlist("pl_1", "Mix")
        val shared = Playlist("pl_ro", "Shared", readOnly = true)
        assertTrue(playlistEditable(mine, all))
        assertFalse(playlistEditable(shared, all))
        assertFalse("no playlistEdit, no edits on any playlist", playlistEditable(mine, MenuWrites(ratings = true)))
        val sheet = ItemMenus.playlist(PlaylistMenuContext(editable = playlistEditable(shared, all)), writes = all)
        assertFalse(MenuAction.RENAME in sheet.all || MenuAction.DELETE in sheet.all)
        val track = ItemMenus.track(TrackMenuContext(removable = playlistEditable(shared, all)), writes = all)
        assertFalse(MenuAction.REMOVE_FROM_PLAYLIST in track.all)
    }
}
