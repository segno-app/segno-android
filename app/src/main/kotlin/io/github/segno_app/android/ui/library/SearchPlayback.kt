package io.github.segno_app.android.ui.library

import io.github.segno_app.core.model.*

internal data class SearchPlayback(val songs: List<Song>, val startIndex: Int)

/**
 * LibraryViews.swift:363: preserve the canonical album queue, including preceding tracks. The album comes from
 * the library index ([album]); an album it cannot give is a failure, never a one-song queue.
 */
internal suspend fun resolveSearchPlayback(song: Song, album: suspend (String) -> AlbumPage?): SearchPlayback {
    val albumId = song.albumId
    if (albumId.isNullOrEmpty()) return SearchPlayback(listOf(song), 0)
    val page = album(albumId) ?: throw NoSuchElementException("album not in the library index")
    return SearchPlayback(page.songs, page.songs.indexOfFirst { it.id == song.id }.coerceAtLeast(0))
}
