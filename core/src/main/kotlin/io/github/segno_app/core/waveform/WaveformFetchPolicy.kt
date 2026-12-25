package io.github.segno_app.core.waveform

/** §6.6: which songs the waveform loop asks Segno for in one `POST /batch/waveforms`. */
object WaveformFetchPolicy {
    /** A song answered `pending`, or in a request that failed, is asked again no sooner than this. */
    const val RETRY_MS = 30_000L
    /** `limits.waveformBatch` when the server does not publish it (§3.6). */
    const val DEFAULT_BATCH = 200

    /**
     * The songs of [window] to ask for now, in window order, each once: no stored waveform ([stored]), not answered
     * `missing` this process ([missing]), not asked within [RETRY_MS] ([lastAskedAt]: when each pending or failed song was
     * last asked); at most [batchLimit] (null: [DEFAULT_BATCH]). Nothing when [enabled] (the server's features are known) is false.
     */
    fun songsToAsk(
        window: List<String>, stored: (String) -> Boolean, missing: Set<String>, lastAskedAt: Map<String, Long>,
        nowMs: Long, batchLimit: Int?, enabled: Boolean,
    ): List<String> {
        if (!enabled) return emptyList()
        val limit = (batchLimit ?: DEFAULT_BATCH).coerceAtLeast(1)
        return window.asSequence().distinct()
            .filter { id -> !stored(id) && id !in missing && lastAskedAt[id]?.let { nowMs - it >= RETRY_MS } != false }
            .take(limit).toList()
    }
}
