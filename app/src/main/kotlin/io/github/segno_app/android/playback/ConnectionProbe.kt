package io.github.segno_app.android.playback

import io.github.segno_app.core.playback.PlaybackController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * One recovery probe per due retry, on the controller's thread. The session and recovery target
 * are captured with the request; a result that arrives after either changed is discarded.
 *
 * ADR-015 §9: the probe is Segno's `GET /health` (no auth, [io.github.segno_app.core.segno.SegnoClient.reachable]); a
 * revoked token shows on the stream itself, so the probe has no `401` path.
 */
internal class ConnectionProbe(
    private val controller: PlaybackController,
    private val session: () -> Session?,
    private val nowMs: () -> Long,
) {
    /** [ping] returns normally when the server answered, throws otherwise. */
    class Session(val token: UUID, val ping: suspend () -> Unit)

    /**
     * The service's probe loop (runs until cancelled). It only acts while a wait is active, once its retry is due
     * (no 5/s poll while waiting). Not collectLatest: a state change inside [runIfDue] must not cancel the
     * effects that follow it; only the sleep before a probe is cut short.
     */
    suspend fun run() {
        while (true) {
            // BAT-6: a paused wait has no probe scheduled (Play, Retry or a network switch schedules one).
            val waiting = controller.state.first { it.waiting?.scheduled == true }.waiting!!
            // Sleep until the retry is due; a changed wait (Retry, Play, a network switch, its end) wakes it early.
            val untilDueMs = waiting.retryAtMs - nowMs()
            if (untilDueMs > 0) { withTimeoutOrNull(untilDueMs) { controller.state.first { it.waiting != waiting } }; continue }
            io.github.segno_app.android.diag.BatteryLog.count(io.github.segno_app.android.diag.BatteryIds.PROBE_LOOP)
            runIfDue()
            // A due probe that left the wait as it was (the session changed during the ping) runs again after the former poll step.
            if (controller.state.value.waiting == waiting) delay(REPEAT_MS)
        }
    }

    suspend fun runIfDue() {
        val waiting = controller.recovery.waiting ?: return
        if (!controller.recovery.due(nowMs())) return
        val requested = session()
        if (requested == null) { controller.probeFailed(); return }
        fun sameSession() = session()?.token == requested.token
        fun sameTarget() = controller.recovery.waiting?.target == waiting.target
        try {
            requested.ping()
            if (sameSession()) controller.probeSucceeded(waiting.target)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            if (sameSession() && sameTarget() && controller.recovery.waiting?.retryAtMs == waiting.retryAtMs) controller.probeFailed()
        }
    }

    companion object {
        /** A due pass that changed nothing is repeated after this (the former poll step), never in a hot loop. */
        const val REPEAT_MS = 200L

        /** The probe of a signed-in session: the decoded `/health` answer, else a failure. */
        fun health(segno: io.github.segno_app.core.segno.SegnoClient): suspend () -> Unit =
            { if (!segno.reachable()) throw java.io.IOException("Server not reachable") }
    }
}
