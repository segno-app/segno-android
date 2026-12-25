package io.github.segno_app.store

// OF-1 `library.db` (one per account: server + user): the Segno index in IndexEntities.kt, the music cache in
// CacheEntities.kt, waveforms in WaveformEntities.kt. Every `folded` column is already folded by the caller (core's
// ArtistFilter.fold); FTS MATCH input must be folded too (see [prefixMatch]).

/**
 * Word-prefix MATCH expression for already folded text: "ange de" -> "ange* de*". Empty when nothing searchable is left.
 * It splits where the unicode61 tokenizer splits (anything that is not a letter, a number or a private-use character),
 * so "r.e.m." gives "r* e* m*", the same terms the index holds. Supplementary-plane characters count as separators.
 */
fun prefixMatch(folded: String): String =
    buildList {
        val word = StringBuilder()
        fun flush() {
            if (word.isNotEmpty()) add("$word*")
            word.clear()
        }
        for (c in folded) if (isTokenChar(c)) word.append(c) else flush()
        flush()
    }.joinToString(" ")

private fun isTokenChar(c: Char): Boolean = when (c.category) {
    CharCategory.UPPERCASE_LETTER, CharCategory.LOWERCASE_LETTER, CharCategory.TITLECASE_LETTER,
    CharCategory.MODIFIER_LETTER, CharCategory.OTHER_LETTER,
    CharCategory.DECIMAL_DIGIT_NUMBER, CharCategory.LETTER_NUMBER, CharCategory.OTHER_NUMBER,
    CharCategory.PRIVATE_USE,
    -> true
    else -> false
}
