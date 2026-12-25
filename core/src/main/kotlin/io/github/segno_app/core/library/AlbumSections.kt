package io.github.segno_app.core.library

import io.github.segno_app.core.model.Song

/** One entry of an album's track list: a disc heading (multi-disc albums only) or a track row. */
sealed interface AlbumRow {
    data class Disc(val disc: Int, val title: String?, val trackCount: Int, val lengthMs: Long) : AlbumRow {
        /** "Disc 1": the part the page draws in caps (the Mac's `DiscSectionHeading`). */
        val name: String get() = "Disc $disc"

        /** What follows [name], drawn as is: "7 songs · 43m" ([CollectionLength]). */
        val facts: String get() = listOfNotNull(songs, CollectionLength.ofMs(lengthMs)).joinToString(" · ")

        /** The heading ([name] · [facts], spec 5.2) as TalkBack says it: "Disc 1, 7 songs, 43 minutes". */
        val spokenLabel: String get() = "$name, $spokenFacts"

        /** [facts] as TalkBack says them: "7 songs, 43 minutes". */
        val spokenFacts: String get() = listOfNotNull(songs, CollectionLength.spokenMs(lengthMs)).joinToString(", ")

        private val songs: String get() = "$trackCount ${if (trackCount == 1) "song" else "songs"}"
    }
    data class Track(val index: Int, val song: Song) : AlbumRow
}

object AlbumSections {
    private fun discOf(song: Song) = maxOf(1, song.discNumber ?: 1)

    fun discCount(songs: List<Song>): Int = songs.map(::discOf).distinct().size

    /**
     * [songs] in canonical order (disc, then track). A single-disc album gets no heading at all. A disc's length is Segno's
     * ([discLengthsMs], `discs`), else its songs' exact lengths added up; rounded once when drawn ([CollectionLength]).
     */
    fun rows(songs: List<Song>, discLengthsMs: Map<Int, Long> = emptyMap()): List<AlbumRow> {
        if (discCount(songs) < 2) return songs.mapIndexed { index, song -> AlbumRow.Track(index, song) }
        val rows = mutableListOf<AlbumRow>()
        var start = 0
        while (start < songs.size) {
            val disc = discOf(songs[start])
            var end = start
            while (end < songs.size && discOf(songs[end]) == disc) end++
            val group = songs.subList(start, end)
            rows += AlbumRow.Disc(disc, group.firstNotNullOfOrNull { it.discSubtitle?.takeIf(String::isNotBlank) },
                group.size, discLengthsMs[disc] ?: group.sumOf { it.lengthMs })
            group.forEachIndexed { offset, song -> rows += AlbumRow.Track(start + offset, song) }
            start = end
        }
        return rows
    }
}
