package io.github.segno_app.core.library

/** "Epica · Omega" under a song's title where no album block names the album (plain queue rows, song lists, sheet headers). */
fun artistAlbumLine(artist: String?, album: String?): String =
    listOfNotNull(artist?.takeIf { it.isNotBlank() }, album?.takeIf { it.isNotBlank() }).joinToString(" · ")
