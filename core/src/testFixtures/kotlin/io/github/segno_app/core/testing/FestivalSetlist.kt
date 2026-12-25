package io.github.segno_app.core.testing

import io.github.segno_app.core.model.Song

/** Authored setlist: one fictional artist, pairs, triples and singles from several albums. */
object FestivalSetlist {
    val songs: List<Song> = listOf("a", "a", "b", "c", "c", "c", "d", "a", "b", "b", "e", "e", "e", "d", "c")
        .mapIndexed { index, album -> Song("set-$index", "Lantern ${index + 1}", albumId = album,
            album = "Chapter ${album.uppercase()}", artist = "Glass Harbour", coverId = album, duration = 190) }
}
