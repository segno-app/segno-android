package io.github.segno_app.core.playback

/**
 * Tells the player's own move on at a song's end from a move by hand (§7.6 `cause: auto`/`repeat`): a song completed
 * (`completedPlayback` changed), then the next occurrence started. Feed it every [PlaybackState] in order.
 */
class AdvanceTracker(state: PlaybackState) {
    private var completion = state.completedPlayback?.id
    private var occurrence = state.currentOccurrence?.item?.occurrence
    private var completionPending = false

    /** True when [state] is the start of the next occurrence after a completed one. */
    fun observe(state: PlaybackState): Boolean {
        if (state.completedPlayback?.id != completion) { completion = state.completedPlayback?.id; completionPending = true }
        val next = state.currentOccurrence?.item?.occurrence
        if (next == occurrence) return false
        val automatic = completionPending && occurrence != null && next != null
        completionPending = false; occurrence = next
        return automatic
    }
}
