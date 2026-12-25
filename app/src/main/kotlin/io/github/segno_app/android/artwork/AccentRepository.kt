package io.github.segno_app.android.artwork

import io.github.segno_app.core.accent.AccentPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * §6.7: Segno's accent of a cover, read from the account's index ([lookup] is
 * [io.github.segno_app.core.segno.IndexReader.accent]); the app derives none. Create one repository per server session; discard it when
 * switching servers.
 *
 * MO-1 owns the memory cache (the front, read on the main thread by [cached]). A cover without an index accent (or any
 * cover while [enabled], `features.accents`, is false) gets [AccentPalette.brand], which the resolver draws in the
 * session's brand fallback like a cover-less album, and is not cached: an accent that arrives later in the feed shows on
 * the next visit.
 */
class AccentRepository(
    private val enabled: () -> Boolean = { true },
    private val lookup: suspend (coverId: String) -> AccentPalette?,
) {
    private val cache = object : LinkedHashMap<String, AccentPalette>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AccentPalette>?) = size > 512
    }

    suspend fun accent(coverArtId: String): AccentPalette = withContext(Dispatchers.IO) {
        synchronized(cache) { cache[coverArtId] }?.let { return@withContext it }
        if (!enabled()) return@withContext FALLBACK
        val found = lookup(coverArtId) ?: return@withContext FALLBACK
        synchronized(cache) { cache[coverArtId] = found }
        found
    }

    /** MO-1: the accent already in memory for [coverArtId], or null; never reads the index (safe on the main thread). */
    fun cached(coverArtId: String): AccentPalette? = synchronized(cache) { cache[coverArtId] }

    private companion object {
        /** A `brand` answer, so such a cover looks like a cover-less album (no retry). */
        val FALLBACK = AccentPalette.brand
    }
}
