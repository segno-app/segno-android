package io.github.segno_app.android.ui.library

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import io.github.segno_app.android.settings.SettingsKeys
import io.github.segno_app.android.settings.readOrDefaults
import io.github.segno_app.android.settings.save
import io.github.segno_app.core.library.PlaylistSort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The library tabs' app-wide choices (Albums sort and density, Playlists sort, the artist "Newest first"), in the app
 * settings DataStore (DB-4). Reads and writes run off the main thread; writes run in [scope] (the app's), so leaving the
 * library screen never drops one.
 */
internal class LibraryPreferences(private val store: DataStore<Preferences>, private val scope: CoroutineScope) {
    data class Saved(val artistNewestFirst: Boolean, val albumSort: AlbumSort, val albumsDense: Boolean, val playlistSort: PlaylistSort)

    /** Unknown or missing names read as the defaults (Recently Added, Name). */
    suspend fun read(): Saved = store.readOrDefaults().let { p ->
        Saved(p[SettingsKeys.ARTIST_NEWEST_FIRST] ?: false,
            AlbumSort.named(p[SettingsKeys.ALBUM_SORT]),
            p[SettingsKeys.ALBUMS_DENSE] ?: false,
            p[SettingsKeys.PLAYLIST_SORT]?.let { name -> PlaylistSort.entries.firstOrNull { it.name == name } } ?: PlaylistSort.NAME)
    }

    fun setArtistNewestFirst(value: Boolean) = write { it[SettingsKeys.ARTIST_NEWEST_FIRST] = value }
    fun setAlbumSort(value: AlbumSort) = write { it[SettingsKeys.ALBUM_SORT] = value.name }
    fun setAlbumsDense(value: Boolean) = write { it[SettingsKeys.ALBUMS_DENSE] = value }
    fun setPlaylistSort(value: PlaylistSort) = write { it[SettingsKeys.PLAYLIST_SORT] = value.name }

    private fun write(transform: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) { scope.launch { store.save(transform) } }
}
