package io.github.segno_app.android.artwork

import io.github.segno_app.core.accent.AccentKind
import io.github.segno_app.core.accent.AccentPalette
import io.github.segno_app.core.accent.ArtworkColor
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * §6.7: [AccentRepository] keeps its API (`accent`, `cached`) but its
 * derivation is a lookup in the account's index ([io.github.segno_app.core.segno.IndexReader.accent]). A cover without an index
 * accent gets [AccentPalette.brand] (the resolver shows the session's brand fallback for it) and is not cached, so an accent arriving later shows on the next
 * visit. Without `features.accents` every accent is the fallback. Synthetic cover ids and colours.
 */
class AccentRepositoryTest {
    private val red = AccentPalette(AccentKind.chromatic, ArtworkColor(0.78, 0.29, 0.32), ArtworkColor(0.78, 0.29, 0.32),
        ArtworkColor(0.93, 0.57, 0.55), ArtworkColor(1.0, 1.0, 1.0), .16, ArtworkColor(0.7, 0.33, 0.31), 1.0)
    private val index = ConcurrentHashMap<String, AccentPalette>()
    private val lookups = AtomicInteger()
    private fun repository(enabled: Boolean = true) =
        AccentRepository(enabled = { enabled }, lookup = { cover -> lookups.incrementAndGet(); index[cover] })

    private fun assertFallback(palette: AccentPalette) = assertEquals(AccentPalette.brand, palette)

    @Test(timeout = 10_000) fun theIndexAccentByCoverIdIsReturnedAndCached() = runBlocking {
        index["cv_1"] = red
        val accents = repository()
        assertEquals(red, accents.accent("cv_1"))
        assertEquals(red, accents.cached("cv_1"))
        assertEquals(red, accents.accent("cv_1"))
        assertEquals("a cached accent is not looked up again", 1, lookups.get())
    }

    /** An album with `accent: null` (no index accent) shows the fallback, never a local colour. */
    @Test(timeout = 10_000) fun aCoverWithoutAnIndexAccentGetsTheFallbackAndIsNotCached() = runBlocking {
        val accents = repository()
        assertFallback(accents.accent("cv_none"))
        assertNull("the fallback is not cached", accents.cached("cv_none"))
    }

    @Test(timeout = 10_000) fun anAccentWrittenToTheIndexAfterAMissShowsOnTheNextVisit() = runBlocking {
        val accents = repository()
        assertFallback(accents.accent("cv_1"))
        index["cv_1"] = red
        assertEquals(red, accents.accent("cv_1"))
        assertEquals(2, lookups.get())
        assertEquals(red, accents.cached("cv_1"))
    }

    @Test(timeout = 10_000) fun withoutTheAccentsFeatureEveryAccentIsTheFallback() = runBlocking {
        index["cv_1"] = red
        val accents = repository(enabled = false)
        assertFallback(accents.accent("cv_1"))
        assertNull(accents.cached("cv_1"))
        assertEquals("no index read without the feature", 0, lookups.get())
    }

    /** Moved from the deleted AccentDeviceTest: 512 covers in memory, the least recently used one leaves first. */
    @Test(timeout = 10_000) fun theMemoryCacheKeeps512CoversAndEvictsTheLeastRecentlyUsed() = runBlocking {
        val accents = repository()
        repeat(513) { index["cover-$it"] = red }
        repeat(512) { accents.accent("cover-$it") }
        accents.accent("cover-0") // refresh its recency: cover-1 is evicted next
        accents.accent("cover-512")
        assertEquals(red, accents.cached("cover-0"))
        assertNull(accents.cached("cover-1"))
        assertEquals(513, lookups.get())
    }
}
