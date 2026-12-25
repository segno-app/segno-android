package io.github.segno_app.core.waveform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §6.6: the waveform loop's request policy, [WaveformFetchPolicy.songsToAsk]. Ask, in one batch, the
 * window's songs that have no stored waveform and were not answered `missing`; a song answered `pending` (or in a
 * failed request) waits [WaveformFetchPolicy.RETRY_MS]; at most the batch limit; nothing without `features.waveforms`.
 */
class WaveformFetchPolicyTest {
    private val now = 1_000_000L

    private fun ask(
        window: List<String>, stored: Set<String> = emptySet(), missing: Set<String> = emptySet(),
        lastAskedAt: Map<String, Long> = emptyMap(), nowMs: Long = now, batchLimit: Int? = 200, enabled: Boolean = true,
    ) = WaveformFetchPolicy.songsToAsk(window, stored::contains, missing, lastAskedAt, nowMs, batchLimit, enabled)

    @Test fun theWindowsSongsWithoutAStoredWaveformInWindowOrder() {
        assertEquals(listOf("so_3", "so_1", "so_4"), ask(listOf("so_3", "so_2", "so_1", "so_4"), stored = setOf("so_2")))
    }

    @Test fun eachSongOnceAndNothingForAnEmptyOrFullyStoredWindow() {
        assertEquals(listOf("so_1", "so_2"), ask(listOf("so_1", "so_2", "so_1")))
        assertTrue(ask(emptyList()).isEmpty())
        assertTrue(ask(listOf("so_1"), stored = setOf("so_1")).isEmpty())
    }

    @Test fun aSongAnsweredMissingIsNotAskedAgain() {
        assertEquals(listOf("so_2"), ask(listOf("so_1", "so_2"), missing = setOf("so_1")))
        assertEquals(listOf("so_2"), ask(listOf("so_1", "so_2"), missing = setOf("so_1"), nowMs = now + 3_600_000))
    }

    /** `pending` and a failed request (network error) are recorded the same way: asked again after 30 s, not sooner. */
    @Test fun aPendingOrFailedSongIsAskedAgainOnlyAfter30Seconds() {
        val asked = mapOf("so_1" to now)
        assertEquals(30_000L, WaveformFetchPolicy.RETRY_MS)
        assertEquals(listOf("so_2"), ask(listOf("so_1", "so_2"), lastAskedAt = asked, nowMs = now + 29_999))
        assertEquals(listOf("so_1", "so_2"), ask(listOf("so_1", "so_2"), lastAskedAt = asked, nowMs = now + 30_000))
    }

    @Test fun atMostTheServersBatchLimit() {
        val window = List(300) { "so_$it" }
        assertEquals(window.take(50), ask(window, batchLimit = 50))
    }

    @Test fun withoutAPublishedLimitAtMost200() {
        assertEquals(200, WaveformFetchPolicy.DEFAULT_BATCH)
        val window = List(250) { "so_$it" }
        assertEquals(window.take(200), ask(window, batchLimit = null))
    }

    @Test fun nothingWithoutTheWaveformsFeature() {
        assertTrue(ask(listOf("so_1", "so_2"), enabled = false).isEmpty())
    }
}
