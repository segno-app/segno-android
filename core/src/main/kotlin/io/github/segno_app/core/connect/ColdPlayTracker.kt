package io.github.segno_app.core.connect

import io.github.segno_app.core.playback.AdvanceTracker
import io.github.segno_app.core.playback.OccurrenceId
import io.github.segno_app.core.playback.PlaybackState
import java.util.UUID

/**
 * Tracks listening time for cold-offline local playback (while `segno-core` is Idle) using the same
 * 60-second-or-natural-end rule as `segno-core` (Connect v2 §4.4), and preserves attempt identity
 * (`playInstanceId`, `heardMs`, `recorded`) across cold-offline -> online handover.
 */
class ColdPlayTracker(
    initialState: PlaybackState = PlaybackState(),
    private val thresholdMs: Long = PLAY_THRESHOLD_MS,
    private val deltaSlackMs: Long = PLAY_DELTA_SLACK_MS,
    private val nextId: () -> String = { UUID.randomUUID().toString() },
) {
    data class RecordedPlay(
        val playInstanceId: String,
        val songId: String,
        val playedMs: Long,
        val startedAt: Long,
        val endedAt: Long,
    )

    data class HandoverAttempt(
        val songId: String,
        val playInstanceId: String,
        val heardMs: Long,
        val recorded: Boolean,
    )

    private data class Attempt(
        val occurrenceId: OccurrenceId,
        val songId: String,
        val durationMs: Long,
        val playInstanceId: String,
        var heardMs: Long = 0L,
        var lastPosMs: Long? = null,
        var lastMonoMs: Long? = null,
        var recorded: Boolean = false,
    )

    private val advance = AdvanceTracker(initialState)
    private var lastFinished = initialState.status == "Finished"
    private var current: Attempt? = null

    fun reset(state: PlaybackState) {
        advance.observe(state)
        lastFinished = state.status == "Finished"
        current = null
    }

    /** Observes a [PlaybackState] transition while in cold-offline mode; returns a play to record if newly qualified. */
    fun observe(state: PlaybackState, positionMs: Long, monoMs: Long, wallMs: Long): RecordedPlay? {
        val prev = current
        val advanced = advance.observe(state)
        val justFinished = state.status == "Finished" && !lastFinished
        lastFinished = state.status == "Finished"

        val nextOcc = state.currentOccurrence
        val sameOccurrence = prev != null && nextOcc != null && nextOcc.item.occurrence == prev.occurrenceId

        var qualified: RecordedPlay? = null
        if (sameOccurrence) {
            if (state.isPlaying) {
                qualified = sampleAttempt(prev, positionMs, monoMs, wallMs)
            } else {
                if (prev.lastPosMs != null) {
                    qualified = sampleAttempt(prev, positionMs, monoMs, wallMs)
                }
                prev.lastPosMs = null
                prev.lastMonoMs = null
            }
        }

        if ((advanced || justFinished) && prev != null && !prev.recorded) {
            prev.recorded = true
            val played = prev.durationMs.coerceAtLeast(prev.heardMs).coerceAtLeast(0L)
            qualified = RecordedPlay(prev.playInstanceId, prev.songId, played, (wallMs - played).coerceAtLeast(0L), wallMs)
        }

        if (!sameOccurrence) {
            current = if (nextOcc != null) {
                Attempt(
                    occurrenceId = nextOcc.item.occurrence,
                    songId = nextOcc.entry.songId,
                    durationMs = nextOcc.entry.durationMs.coerceAtLeast(0L),
                    playInstanceId = nextId(),
                    lastPosMs = if (state.isPlaying) positionMs.coerceAtLeast(0L) else null,
                    lastMonoMs = if (state.isPlaying) monoMs else null,
                )
            } else {
                null
            }
        }
        return qualified
    }

    /** Periodic sampling tick while cold-offline audio is actively playing. */
    fun sample(state: PlaybackState, positionMs: Long, monoMs: Long, wallMs: Long): RecordedPlay? {
        if (!state.isPlaying) return null
        val occ = state.currentOccurrence ?: return null
        var a = current
        if (a == null || a.occurrenceId != occ.item.occurrence) {
            a = Attempt(
                occurrenceId = occ.item.occurrence,
                songId = occ.entry.songId,
                durationMs = occ.entry.durationMs.coerceAtLeast(0L),
                playInstanceId = nextId(),
            )
            current = a
        }
        return sampleAttempt(a, positionMs, monoMs, wallMs)
    }

    /** Samples one final interval and returns the active attempt's identity + progress for online handover. */
    fun prepareHandover(state: PlaybackState, positionMs: Long, monoMs: Long, wallMs: Long): Pair<RecordedPlay?, HandoverAttempt?> {
        val recorded = sample(state, positionMs, monoMs, wallMs)
        val a = current ?: return recorded to null
        return recorded to HandoverAttempt(a.songId, a.playInstanceId, a.heardMs, a.recorded)
    }

    private fun sampleAttempt(a: Attempt, positionMs: Long, monoMs: Long, wallMs: Long): RecordedPlay? {
        val pos = positionMs.coerceAtLeast(0L)
        val prevPos = a.lastPosMs
        val prevMono = a.lastMonoMs
        if (prevPos != null && prevMono != null) {
            val dt = (monoMs - prevMono).coerceAtLeast(0L)
            val dp = pos - prevPos
            if (dp > 0L && dp <= dt + deltaSlackMs) {
                a.heardMs += dp
            }
        }
        a.lastPosMs = pos
        a.lastMonoMs = monoMs
        if (!a.recorded && a.heardMs >= thresholdMs) {
            a.recorded = true
            val played = a.heardMs
            return RecordedPlay(a.playInstanceId, a.songId, played, (wallMs - played).coerceAtLeast(0L), wallMs)
        }
        return null
    }

    companion object {
        const val PLAY_THRESHOLD_MS = 60_000L
        const val PLAY_DELTA_SLACK_MS = 2_000L
    }
}
