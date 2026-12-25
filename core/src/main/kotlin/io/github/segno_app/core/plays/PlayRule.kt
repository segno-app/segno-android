package io.github.segno_app.core.plays

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Segno Connect §2.13: what counts as a play (the same rule Segno applies to live plays and `POST /plays`): once per song
 * start, when the forward progress while playing reaches half the song or 4 minutes, whichever comes first; a song of
 * 30 s or less once 90 % of it was heard (Segno; before: never); a seek adds nothing (also seeking back). Fed with samples of the player (each state change and a coarse tick
 * while playing); [onPlay] gets the song, the played time and the wall-clock start.
 */
class PlayTracker(private val onPlay: (Play) -> Unit) {
    data class Play(val occurrence: Any, val songId: String, val playedMs: Long, val startedAtMs: Long, val endedAtMs: Long)

    private var occurrence: Any? = null
    private var songId: String? = null
    private var durationMs = 0L
    private var lastPosition = 0L
    private var lastElapsed = 0L
    private var wasPlaying = false
    private var played = 0L
    private var startedAt = 0L
    private var counted = false
    private var seeks = 0L

    /**
     * One look at the player: [occurrence] identifies this start of the song (a repeat is a new one), [seeks] counts
     * explicit seeks (a jump in position without one, e.g. at a boundary, adds at most the elapsed time).
     */
    fun sample(occurrence: Any?, songId: String?, durationMs: Long, positionMs: Long, playing: Boolean, seeks: Long,
        elapsedMs: Long, wallMs: Long) {
        if (occurrence != this.occurrence) {
            this.occurrence = occurrence; this.songId = songId; this.durationMs = durationMs
            played = 0; counted = false; startedAt = wallMs; lastPosition = positionMs; lastElapsed = elapsedMs
            wasPlaying = playing; this.seeks = seeks
            return
        }
        if (durationMs > 0) this.durationMs = durationMs
        if (seeks != this.seeks) { this.seeks = seeks; lastPosition = positionMs; lastElapsed = elapsedMs; wasPlaying = playing; return }
        if (wasPlaying) {
            val advanced = positionMs - lastPosition
            val wall = elapsedMs - lastElapsed
            if (advanced > 0) played += minOf(advanced, wall + SLACK_MS)
        }
        lastPosition = positionMs; lastElapsed = elapsedMs; wasPlaying = playing
        val id = this.songId
        if (!counted && id != null && counts(this.durationMs, played)) {
            counted = true
            onPlay(Play(occurrence ?: return, id, played, startedAt, wallMs))
        }
    }

    /**
     * How long, at the current progress, until this occurrence reaches the threshold (null: counted, not countable, or
     * nothing sampled): the caller samples again then, so a skip right after the threshold still counts.
     */
    fun untilThresholdMs(): Long? {
        if (counted || songId == null || durationMs <= 0) return null
        return (threshold(durationMs) - played).coerceAtLeast(0)
    }

    /**
     * The coarse tick: while [playingOccurrence] says playing (paired with the current occurrence, so a song change
     * restarts it), a [sample] now and then every [TICK_MS], or just after the threshold is due when that is sooner, so a
     * play is counted mid-song even when the song is skipped right after it, a short gapless song included. Audit 17: no
     * wakeups while not actually playing (no progress can accrue; the caller samples every state change itself).
     */
    suspend fun tick(playingOccurrence: Flow<Pair<Boolean, Any?>>, sample: () -> Unit) {
        playingOccurrence.distinctUntilChanged().collectLatest { (playing, _) ->
            while (playing) {
                sample()
                delay(untilThresholdMs()?.let { minOf(TICK_MS, it + THRESHOLD_SLACK_MS) } ?: TICK_MS)
            }
        }
    }

    companion object {
        const val TICK_MS = 20_000L
        const val THRESHOLD_SLACK_MS = 300L
        const val MIN_SONG_MS = 30_000L
        const val CAP_MS = 240_000L
        private const val SLACK_MS = 1_000L

        /** The forward progress a song of [durationMs] needs: 90 % up to 30 s, else half the song or 4 minutes. */
        fun threshold(durationMs: Long): Long =
            if (durationMs <= MIN_SONG_MS) (durationMs * 9 + 9) / 10 else minOf(durationMs / 2, CAP_MS)

        fun counts(durationMs: Long, playedMs: Long): Boolean = durationMs > 0 && playedMs >= threshold(durationMs)
    }
}
