package io.github.segno_app.core.model

/**
 * Retained by the screen model; both accent and Play newest use [newestRelease]. Always in the server's order
 * (§5.2 `include=albums`, then the index's name order), never re-sorted here (ADR-014 §4: `ArtistDiscography` is gone).
 */
data class ArtistProjection(
    val oldest: List<Album> = emptyList(),
    val newest: List<Album> = emptyList(),
    val appearances: List<Album> = emptyList(),
) {
    val newestRelease: Album? get() = newest.firstOrNull()
    /** PF-10a: the artist sheet's Play and Add to queue take every release in the server's (chronological) order. */
    val playOrder: List<Album> get() = oldest
    val oldestLayout = DiscographyLayout(oldest)
    val newestLayout = DiscographyLayout(newest)
    /** AR-3: "Appears on" uses the same Timeline rows, so it follows the same year order. */
    private val appearancesOldest = DiscographyLayout(appearances)
    private val appearancesNewest = DiscographyLayout(newestFirst(appearances))
    fun layout(newestFirst: Boolean): DiscographyLayout = if (newestFirst) newestLayout else oldestLayout
    fun appearancesLayout(newestFirst: Boolean): DiscographyLayout = if (newestFirst) appearancesNewest else appearancesOldest

    /**
     * As on the Mac: the own releases by Segno's release type, Albums first, then EPs, Singles, Live and
     * Compilations, each in the sort order of [newestFirst]; empty sections are left out. Any other type counts as Albums.
     */
    fun sections(newestFirst: Boolean): List<DiscographySection> {
        val all = layout(newestFirst).albums
        return DiscographySection.ORDER.mapNotNull { title ->
            all.filter { DiscographySection.of(it) == title }.takeIf { it.isNotEmpty() }?.let { DiscographySection(title, DiscographyLayout(it)) }
        }
    }

    companion object {
        /**
         * ADR-014 §4: the artist page from the index, in the server's order (own releases, then those the artist
         * only appears on). Newest first reverses the dated releases and keeps the undated ones last.
         */
        fun ordered(own: List<Album>, appearances: List<Album>) = ArtistProjection(own, newestFirst(own), appearances)

        private fun newestFirst(albums: List<Album>) = albums.filter { it.releaseYear != null }.reversed() + albums.filter { it.releaseYear == null }
    }
}

/**
 * Timeline: one row per release, the same for 1, few and many releases. Only the first
 * row of a year shows the year; undated releases (always last) show "–" once.
 */
data class DiscographyLayout(val albums: List<Album>) {
    /** The year label of each row, or null when the row above has the same year. */
    val yearLabels: List<String?> = albums.mapIndexed { i, album ->
        yearOf(album).takeIf { i == 0 || yearOf(albums[i - 1]) != it }
    }

    companion object {
        const val UNDATED = "–"
        fun yearOf(album: Album): String = album.releaseYear?.toString() ?: UNDATED
    }
}

/** One section of the discography: [title] ("Albums", "EPs", …) and its rows. */
data class DiscographySection(val title: String, val layout: DiscographyLayout) {
    companion object {
        val ORDER = listOf("Albums", "EPs", "Singles", "Live", "Compilations")

        /** The section of an album from Segno's `releaseTypes` (its first known type); no client-side guessing. */
        fun of(album: Album): String = when (io.github.segno_app.core.library.ReleaseTypeLabel.of(album.releaseTypes)) {
            "EP" -> "EPs"
            "Single" -> "Singles"
            "Live" -> "Live"
            "Compilation" -> "Compilations"
            else -> "Albums"
        }
    }
}
