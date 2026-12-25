package io.github.segno_app.core.library

import io.github.segno_app.core.model.Playlist
import java.text.Collator
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

/** Sorts of the Playlists tab (-approved labels). Sorting is local: `getPlaylists` returns everything at once. */
enum class PlaylistSort(val label: String) {
    NAME("Name"), CHANGED("Recently changed"), CREATED("Recently created"), TRACKS("Most songs"), LONGEST("Longest")
}

/** Order, letter sections and the metadata line of the Playlists tab. */
object PlaylistOrder {
    /**
     * Name key: a leading article ("The Mix") does not decide the letter. The name is Segno's,
     * as it is (no "[Auto]"/"[Setlist]" tags any more).
     */
    private fun nameKey(playlist: Playlist) = artistSortKey(playlist.name, DefaultIgnoredArticles)

    /**
     * [playlists] in [sort] order. Name is A-Z with "#" first; the others are descending by their
     * value, a playlist without one last, and every tie falls back to Name, so the order never depends on the server's.
     */
    fun sort(sort: PlaylistSort, playlists: List<Playlist>, locale: Locale = Locale.getDefault()): List<Playlist> {
        val byName = nameOrder(playlists, locale)
        // sortedBy is stable: equal values keep the Name order above.
        return when (sort) {
            PlaylistSort.NAME -> byName
            PlaylistSort.CHANGED -> newestFirst(byName) { it.changed }
            PlaylistSort.CREATED -> newestFirst(byName) { it.created }
            PlaylistSort.TRACKS -> byName.sortedByDescending { it.songCount ?: 0 }
            PlaylistSort.LONGEST -> byName.sortedByDescending { it.duration ?: 0 }
        }
    }

    /** Each date is parsed once, not once per comparison. */
    private fun newestFirst(playlists: List<Playlist>, date: (Playlist) -> String?): List<Playlist> =
        playlists.map { it to instant(date(it)) }.sortedByDescending { it.second }.map { it.first }

    private fun nameOrder(playlists: List<Playlist>, locale: Locale): List<Playlist> {
        val collator = Collator.getInstance(locale).apply { strength = Collator.SECONDARY }
        class Keyed(val playlist: Playlist, val letter: Char, val key: String)
        return playlists.map { val k = nameKey(it); Keyed(it, sectionLetter(k), foldKey(k)) }
            .sortedWith(compareBy<Keyed>({ rank(it.letter) }).thenComparator { a, b -> collator.compare(a.key, b.key) }
                .thenBy { it.playlist.name }.thenBy { it.playlist.id })
            .map { it.playlist }
    }

    /** Letter sections of a Name-sorted list, from [AlbumSectionThreshold] playlists up like Albums; none for any other sort. */
    fun sections(sort: PlaylistSort, sorted: List<Playlist>): List<LibrarySection> =
        if (sort != PlaylistSort.NAME || sorted.size < AlbumSectionThreshold) emptyList()
        else sorted.map { sectionLetter(nameKey(it)).toString() }.toLibrarySections()

    /**
     * "24 songs · 1h 32m" ([CollectionLength]), plus "· 3 days ago" for Recently changed (its `changed` time) and
     * for Recently created (its `created` time), without an "updated"/"created" word (PF-6). A part the server did not send is left out.
     */
    /** [songs]: the count's own words in place of "N songs" (offline: "21 of 23 songs"). */
    fun metadata(playlist: Playlist, sort: PlaylistSort, now: Instant = Instant.now(), locale: Locale = Locale.getDefault(),
        songs: String? = null): String =
        metadataParts(playlist, sort, now, locale, songs) { CollectionLength.of(it) }.joinToString(" · ")

    /** [metadata] as TalkBack says it: "24 songs, 1 hour 32 minutes, 3 days ago". */
    fun spokenMetadata(playlist: Playlist, sort: PlaylistSort, now: Instant = Instant.now(), locale: Locale = Locale.getDefault(),
        songs: String? = null): String =
        metadataParts(playlist, sort, now, locale, songs) { CollectionLength.spoken(it) }.joinToString(", ")

    private fun metadataParts(playlist: Playlist, sort: PlaylistSort, now: Instant, locale: Locale, songs: String?,
        length: (Int) -> String?): List<String> {
        val timeStamp = when (sort) {
            PlaylistSort.CHANGED -> instant(playlist.changed)?.let { relativeTime(it, now) }
            PlaylistSort.CREATED -> instant(playlist.created)?.let { relativeTime(it, now) }
            else -> null
        }
        return listOfNotNull(songs ?: songs(playlist.songCount ?: 0, locale), playlist.duration?.let(length), timeStamp)
    }

    fun songs(count: Int, locale: Locale = Locale.getDefault()): String =
        NumberFormat.getIntegerInstance(locale).format(count) + if (count == 1) " song" else " songs"

    /** "just now", "5 min ago", "3 h ago", "yesterday", "4 days ago", "2 weeks ago", "3 months ago", "1 year ago". */
    fun relativeTime(then: Instant, now: Instant): String {
        val elapsed = Duration.between(then, now)
        val days = elapsed.toDays()
        return when {
            elapsed.toMinutes() < 1 -> "just now"
            elapsed.toHours() < 1 -> "${elapsed.toMinutes()} min ago"
            days < 1 -> "${elapsed.toHours()} h ago"
            days == 1L -> "yesterday"
            days < 7 -> "$days days ago"
            days < 30 -> plural(days / 7, "week")
            days < 365 -> plural(minOf(days / 30, 11), "month")
            else -> plural(days / 365, "year")
        }
    }

    private fun plural(n: Long, unit: String) = "$n $unit${if (n == 1L) "" else "s"} ago"

    private fun instant(value: String?): Instant? = AlbumSectioner.parseDate(value, ZoneOffset.UTC)?.toInstant()
}
