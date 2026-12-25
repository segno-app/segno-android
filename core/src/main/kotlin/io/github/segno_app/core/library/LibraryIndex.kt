package io.github.segno_app.core.library

import io.github.segno_app.core.model.Album
import io.github.segno_app.core.model.Artist
import java.text.Normalizer
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/**
 * One section of a long library list (spec §0.2/§2): [label] for the header, [count] items starting at [start]
 * in the item list (items only, without headers).
 */
data class LibrarySection(val label: String, val count: Int, val start: Int)

/** The default ignored articles: the Playlists tab's name key drops them (playlists carry no server sort name). */
val DefaultIgnoredArticles: List<String> = listOf("The", "El", "La", "Los", "Las", "Le", "Les", "Os", "As", "O", "A")

/** Thresholds (spec §0.4): the index features appear from this many items, decided per library load. */
const val ArtistIndexThreshold = 30
const val AlbumSectionThreshold = 60

/** Section letter of a sort key: NFD fold-down plus the non-decomposing letters (Ø, Æ, Œ, ß, Þ, Ł); anything else is "#". */
fun sectionLetter(key: String): Char = foldKey(key).firstOrNull()?.takeIf { it in 'a'..'z' }?.uppercaseChar() ?: '#'

private val extraFolds = mapOf('ø' to "o", 'æ' to "ae", 'œ' to "oe", 'ł' to "l", 'đ' to "d", 'ð' to "d", 'þ' to "th", 'ß' to "ss", 'ı' to "i")

/**
 * The local sort key of a name with no server order (playlists): diacritics removed (NFD,
 * combining marks dropped, a few non-decomposing letters mapped), case-folded. Album and artist name order is Segno's
 * `sortKey` (ADR-014 §2), never this.
 */
internal fun foldKey(name: String): String {
    val folded = Normalizer.normalize(name.trim().lowercase(), Normalizer.Form.NFD)
    return buildString {
        for (c in folded) if (Character.getType(c) != Character.NON_SPACING_MARK.toInt()) append(extraFolds[c] ?: c.toString())
    }
}

/** The name without one of [ignoredArticles] ("The Velvet Orchard" goes under V). */
fun artistSortKey(name: String, ignoredArticles: List<String>): String {
    val trimmed = name.trim()
    for (article in ignoredArticles) {
        if (trimmed.length > article.length + 1 && trimmed.startsWith("$article ", ignoreCase = true))
            return trimmed.substring(article.length + 1).trimStart()
    }
    return trimmed
}

/** The Artists tab's list with its letter sections, in the index's order and runs (§4.5, §5.4), never re-sorted here. */
class ArtistIndex private constructor(val artists: List<Artist>, val sections: List<LibrarySection>) {
    /** Section of the artist at [index], by binary search; -1 when [sections] is empty. */
    fun sectionOf(index: Int): Int = sectionAt(sections, index)

    companion object {
        /** ADR-014 §4: the index's order and letter runs as Segno sends them (§4.5, §5.4), never re-sorted here. */
        fun ordered(artists: List<Artist>, sections: List<LibrarySection>) = ArtistIndex(artists, sections)
    }
}

internal fun rank(letter: Char) = if (letter == '#') 0 else letter - 'A' + 1

/** One section per run of equal labels, in list order (a label that comes back later starts a new section). */
fun List<String>.toLibrarySections(): List<LibrarySection> {
    val sections = mutableListOf<LibrarySection>()
    var start = 0
    for (i in 1..size) {
        if (i == size || this[i] != this[start]) {
            sections += LibrarySection(this[start], i - start, start)
            start = i
        }
    }
    return sections
}

internal fun sectionAt(sections: List<LibrarySection>, index: Int): Int {
    if (sections.isEmpty()) return -1
    var low = 0; var high = sections.lastIndex
    while (low < high) {
        val mid = (low + high + 1) / 2
        if (sections[mid].start <= index) low = mid else high = mid - 1
    }
    return low
}

/** Case- and diacritic-insensitive substring filter (spec §1 Filter); [Match.range] indexes the original name. */
object ArtistFilter {
    data class Match(val artist: Artist, val range: IntRange)

    /** A name folded once: [text] is the folded string, [origin] maps each folded char to its index in the original. */
    class Folded internal constructor(val text: String, internal val origin: IntArray, private val length: Int) {
        /** Range in the original name for a match of [length] folded chars at [at]; trailing combining marks stay inside it. */
        fun range(at: Int, length: Int): IntRange {
            val end = if (at + length < origin.size) origin[at + length] else this.length
            return origin[at] until end
        }
    }

    /** Folds one character to one character (null for a combining mark, which has no place of its own). */
    private fun fold(c: Char): Char? {
        if (Character.getType(c) == Character.NON_SPACING_MARK.toInt()) return null
        val base = Normalizer.normalize(c.toString(), Normalizer.Form.NFD).firstOrNull() ?: c
        return when (val lower = base.lowercaseChar()) {
            'ø' -> 'o'; 'æ' -> 'a'; 'œ' -> 'o'; 'ß' -> 's'; 'þ' -> 't'; 'ł' -> 'l'; 'đ', 'ð' -> 'd'; 'ı' -> 'i'
            else -> lower
        }
    }

    fun fold(text: String): String = folded(text).text

    fun folded(text: String): Folded {
        val out = StringBuilder(text.length)
        val origin = IntArray(text.length)
        text.forEachIndexed { i, c -> fold(c)?.let { origin[out.length] = i; out.append(it) } }
        return Folded(out.toString(), origin.copyOf(out.length), text.length)
    }

    /** The names folded once, for a list that is filtered again on every keystroke. */
    class Index(val artists: List<Artist>) {
        private val names = artists.map { folded(it.name) }
        fun matches(query: String): List<Match> {
            val needle = fold(query.trim())
            if (needle.isEmpty()) return artists.map { Match(it, IntRange.EMPTY) }
            val result = ArrayList<Match>()
            for (i in artists.indices) {
                val at = names[i].text.indexOf(needle)
                if (at >= 0) result += Match(artists[i], names[i].range(at, needle.length))
            }
            return result
        }
    }

    fun matches(artists: List<Artist>, query: String): List<Match> = Index(artists).matches(query)
}

/** "Recently played" faces (spec §1): artists of the recently played albums, de-duplicated, compilations skipped. */
fun recentArtists(recentAlbums: List<Album>, library: List<Artist>, limit: Int = 10): List<Artist> {
    val byId = library.associateBy { it.id }
    val seen = HashSet<String>()
    val result = mutableListOf<Artist>()
    for (album in recentAlbums) {
        if (album.isCompilation == true || album.artistName.equals("Various Artists", ignoreCase = true)) continue
        val reference = album.artists?.firstOrNull()
        val id = reference?.id ?: album.artistId ?: continue
        if (!seen.add(id)) continue
        result += byId[id] ?: Artist(id, reference?.name ?: album.artistName)
        if (result.size == limit) break
    }
    return result
}

/**
 * Album sorts that carry sections (spec §2 "Sections per sort"). [HIGHLIGHTS]: Best New, Segno's `sort=highlights`, by
 * the year it is ordered by ([Album.highlightsYear]): every year on its own and "Undated" last, as on the Mac.
 */
enum class AlbumSectionKind {
    TITLE, ADDED, RELEASED, PLAYED, HIGHLIGHTS;

    /**
     * Its sections are letters (Title), headed by a plain letter; the others (months, years, "Undated", play tiers) by a
     * caps label, as the Mac's `BrowserHeading`.
     */
    val letters: Boolean get() = this == TITLE
}

object AlbumSectioner {
    /**
     * Sections for [albums] in list order; none below [AlbumSectionThreshold] albums. Empty sections never appear. Title's
     * are [letters], the index's §5.4 letter runs of the same list (name order is Segno's `sortKey`, never cut here).
     */
    fun sections(kind: AlbumSectionKind, albums: List<Album>, letters: List<LibrarySection>,
        now: ZonedDateTime = ZonedDateTime.now(), locale: Locale = Locale.getDefault()): List<LibrarySection> {
        if (albums.size < AlbumSectionThreshold) return emptyList()
        val labels: List<String> = when (kind) {
            AlbumSectionKind.TITLE -> return letters
            AlbumSectionKind.ADDED -> albums.map { dateLabel(parseDate(it.created, now.zone), now, locale, days = false) }
            AlbumSectionKind.PLAYED -> albums.map { dateLabel(parseDate(it.played, now.zone), now, locale, days = true) }
            // As on the Mac: every year, then "Undated"; no decades (a caps heading would read "1980S").
            AlbumSectionKind.RELEASED -> albums.map { it.releaseYear?.toString() ?: "Undated" }
            AlbumSectionKind.HIGHLIGHTS -> albums.map { it.highlightsYear?.toString() ?: "Undated" }
        }
        return labels.toLibrarySections()
    }

    /** An album's date (`created`, `played`) in [zone]; null when missing or unreadable. */
    fun parseDate(value: String?, zone: ZoneId): ZonedDateTime? {
        if (value.isNullOrBlank()) return null
        return try { OffsetDateTime.parse(value).atZoneSameInstant(zone) } catch (_: Exception) {
            try { Instant.parse(value).atZone(zone) } catch (_: Exception) {
                try { LocalDate.parse(value.take(10)).atStartOfDay(zone) } catch (_: Exception) { null }
            }
        }
    }

    private fun month(date: ZonedDateTime, locale: Locale, style: TextStyle) = date.month.getDisplayName(style, locale)

    /**
     * Recently Added: This week (since Monday 00:00) · Earlier in {Month} · earlier months of this year · years.
     * Recently Played adds Today and Yesterday in front.
     */
    private fun dateLabel(date: ZonedDateTime?, now: ZonedDateTime, locale: Locale, days: Boolean): String {
        if (date == null) return "Unknown date"
        val today = now.toLocalDate()
        val day = date.toLocalDate()
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return when {
            days && !day.isBefore(today) -> "Today"
            days && day == today.minusDays(1) -> "Yesterday"
            !day.isBefore(monday) -> "This week"
            day.year == today.year && day.month == today.month -> "Earlier in ${month(date, locale, TextStyle.FULL)}"
            day.year == today.year -> month(date, locale, TextStyle.FULL)
            else -> "${day.year}"
        }
    }

}
