package io.github.segno_app.core.library

/**
 * PF-9a: the display label of an album's release type. Servers send the type in any case ("album", "EP", "Single"); every place that
 * shows one uses this, so the case is the same everywhere. Known types get their usual spelling, an unknown one gets a capital first
 * letter and keeps the rest; no type at all is "Album".
 */
object ReleaseTypeLabel {
    private val known = mapOf(
        "album" to "Album", "ep" to "EP", "single" to "Single", "compilation" to "Compilation", "live" to "Live",
        "soundtrack" to "Soundtrack", "remix" to "Remix", "mixtape" to "Mixtape", "demo" to "Demo", "broadcast" to "Broadcast",
        "audiobook" to "Audiobook", "spokenword" to "Spoken word", "spoken word" to "Spoken word", "interview" to "Interview",
        "djmix" to "DJ mix", "dj-mix" to "DJ mix", "dj mix" to "DJ mix", "other" to "Other",
    )

    /** The label of one type string; null for a blank one. */
    fun label(type: String?): String? {
        val trimmed = type?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return known[trimmed.lowercase()] ?: trimmed.replaceFirstChar { it.uppercaseChar() }
    }

    /** The label of an album's first release type, "Album" when it has none. */
    fun of(types: List<String>?): String = types?.firstNotNullOfOrNull { label(it) } ?: "Album"

    /**
     * Now Playing's header word, the Mac's rule (the Mac app's `DiscographyOrder.kindWord(of:)` with
     * `UpNextRows.releaseWord`'s "Album" default): "Album", "EP" or "Single" when the release is only these (several of
     * them: the first of album, EP, single); a release also marked live, compilation, soundtrack or anthology takes that
     * word (in that order); no type, or none with a word, is "Album". Unlike [of], which takes the first type and knows
     * more words ("album, live" is "Album" there, "Live" here).
     */
    fun kindWord(types: List<String>?): String {
        val set = types.orEmpty().mapTo(HashSet()) { it.trim().lowercase() }
        val plain = PlainKinds.firstOrNull { it.first in set }
        if (plain != null && PlainKinds.map { it.first }.containsAll(set)) return plain.second
        return OtherKinds.firstOrNull { it.first in set }?.second ?: "Album"
    }

    private val PlainKinds = listOf("album" to "Album", "ep" to "EP", "single" to "Single")
    private val OtherKinds = listOf("live" to "Live", "compilation" to "Compilation", "soundtrack" to "Soundtrack", "anthology" to "Anthology")
}
