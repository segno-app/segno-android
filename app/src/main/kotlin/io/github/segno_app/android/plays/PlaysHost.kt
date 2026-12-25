package io.github.segno_app.android.plays

import android.content.Context
import io.github.segno_app.android.session.Session
import io.github.segno_app.android.session.SessionState
import io.github.segno_app.core.plays.PlaysCoordinator
import io.github.segno_app.core.plays.PlaysOutbox
import io.github.segno_app.core.plays.PlaysSession
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * ADR-015 §8: app-scope wiring of the plays outbox (`POST /plays`, §9.2). It follows the signed-in session and
 * retries when a network returns. It lives in the application so
 * plays are recorded with the screen off. [scope] must be a main-thread scope.
 */
class PlaysHost(
    context: Context,
    private val scope: CoroutineScope,
    sessions: StateFlow<SessionState>,
    /** A Segno `401` for the session's token (NeedsLogin). */
    private val unauthorized: suspend (UUID) -> Unit,
    /** `accepted > 0`: the library sync runs (its host's rules decide when), so Recently Played follows. */
    private val accepted: () -> Unit,
    /** Each default network's `onAvailable` ([io.github.segno_app.android.net.NetworkMonitor.available]): the outbox tries now. */
    networkAvailable: Flow<Unit>,
    quiet: io.github.segno_app.android.playback.QuietPlayback? = null,
    gate: io.github.segno_app.core.connectivity.ServerGate? = null,
) {
    /** The durable outbox; entries carry their account key and go out only with that account's session. */
    val outbox = PlaysOutbox(File(context.applicationInfo.dataDir, "files/plays.json"))
    // BAT-2: while screen off and playing, plays wait (persisted) for the next boundary (PlaybackService's onSaved calls
    // flushBatch), the batch timer, or the screen turning on / playback stopping.
    val coordinator = PlaysCoordinator(scope, outbox, defersSubmissions = { quiet?.quiet?.value == true }, gate = gate,
        log = { android.util.Log.w("SegnoPlays", it) })
    private var activeToken: UUID? = null

    init {
        // Segno Connect §2.13: Segno records every live play itself; the outbox gets only the plays it could not see
        // (offline mode, or the holder's writes were not getting through), from the playback service's PlayTracker.
        scope.launch {
            sessions.collect { state ->
                val connected = state as? SessionState.Connected
                val session = connected?.session
                if (session?.token == activeToken) {
                    // The same session verified (`GET /server` answered): plays recorded meanwhile may go now.
                    if (connected?.verified == true) coordinator.onNetworkAvailable()
                    return@collect
                }
                activeToken = session?.token
                coordinator.setSession(session?.let(::playsSession))
            }
        }
        quiet?.let { q -> scope.launch { q.quiet.collect { if (!it) coordinator.flushBatch() } } }
        scope.launch { networkAvailable.collect { coordinator.onNetworkAvailable() } }
    }

    /** Sign-out: try to send the unsent plays while the login still works; takes at most [SIGN_OUT_FLUSH_MS], failures keep them. */
    suspend fun flushForSignOut() {
        try { kotlinx.coroutines.withTimeoutOrNull(SIGN_OUT_FLUSH_MS) { coordinator.flushNow() } }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { /* the plays stay */ }
    }

    private fun playsSession(session: Session) = PlaysSession(
        key = session.accountKey,
        api = { clientNow, plays -> session.segno.plays(clientNow, plays) },
        // Until the server answered in this run the plays are recorded and wait.
        answered = { session.server != null },
        batchSize = { session.server?.limits?.playsPerUpload?.takeIf { it > 0 } },
        onUnauthorized = { scope.launch { unauthorized(session.token) } },
        onAccepted = accepted,
    )

    companion object {
        const val SIGN_OUT_FLUSH_MS = 10_000L
    }
}
