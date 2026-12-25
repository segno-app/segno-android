package io.github.segno_app.android.session

import io.github.segno_app.core.segno.LibrarySync
import io.github.segno_app.core.segno.SegnoError
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ADR-014 §2: one [LibrarySync] per signed-in session, created when the session is verified (`Connected(…, true)`: after
 * sign-in, or after restore once `GET /server` answered) and cancelled when it ends. Before that, and offline, the index
 * is only read. Triggers (verified, app to the front, pull-to-refresh, network back, push, the app's own writes) go to the
 * current sync; without a verified session they are dropped. There is no periodic poll.
 */
class LibrarySyncHost(
    private val sessions: StateFlow<SessionState>,
    private val scope: CoroutineScope,
    /** True while the app is in front (`ProcessLifecycleOwner` started): one trigger on each start. */
    private val foreground: Flow<Boolean> = flowOf(false),
    /** A Segno `401 unauthorized` from the sync of the session with this token (`segnoUnauthorized`: NeedsLogin). */
    private val onUnauthorized: suspend (UUID) -> Unit = {},
    /** Asks a restored but unverified session's `GET /server` again (`SessionRepository.reverify`). */
    private val reverify: suspend () -> Unit = {},
    /** Where the worker runs, never Main (feed pages of up to `limit` objects are decoded there). */
    private val work: CoroutineContext = Dispatchers.Default,
    /** Builds the sync of a verified session (its account's `library.db`, `limits.pageSize`). */
    private val create: (Session) -> LibrarySync,
) {
    private val mutableCurrent = MutableStateFlow<LibrarySync?>(null)
    /** The sync of the current verified session; null otherwise. */
    val current: StateFlow<LibrarySync?> get() = mutableCurrent

    /** True while the current sync's last run failed (a first snapshot that fails shows the failed state). */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val failed: Flow<Boolean> get() = mutableCurrent
        .flatMapLatest { sync -> sync?.status?.map { it is LibrarySync.Status.Failed } ?: flowOf(false) }
        .distinctUntilChanged()

    /**
     * Emits on subscription and after each run of the current sync that ended caught up (the
     * index may now hold hashes it lacked).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val completed: Flow<Unit> get() = mutableCurrent
        .flatMapLatest { sync -> sync?.completedRuns?.map { } ?: emptyFlow() }

    /** Follows [sessions] until [scope] ends. */
    fun start(): Job = scope.launch {
        // One sync per verified session (by its token); anything else (unverified, needs login, signed out) has none.
        launch {
            var session: Session? = null
            var worker: Job? = null
            sessions.collect { state ->
                val verified = (state as? SessionState.Connected)?.takeIf { it.verified }?.session
                if (verified?.token == session?.token) return@collect
                worker?.cancel()
                mutableCurrent.value = null
                session = verified
                if (verified != null) {
                    val sync = create(verified)
                    worker = launch(work) {
                        sync.launchIn(this)
                        // A revoked device token ends the session (the re-login sheet, spec §12.2); the host then drops the sync.
                        sync.status.collect { status ->
                            val problem = (status as? LibrarySync.Status.Failed)?.error as? SegnoError.Problem
                            if (problem?.unauthorized == true) withContext(NonCancellable) { onUnauthorized(verified.token) }
                        }
                    }
                    mutableCurrent.value = sync
                    sync.trigger() // the session became verified
                } else worker = null
            }
        }
        launch {
            combine(foreground, mutableCurrent, sessions) { front, sync, state -> Triple(front, sync, unverified(state)) }
                .distinctUntilChanged()
                .collect { (front, sync, unverified) ->
                    if (!front) return@collect
                    if (sync == null && unverified) askAgain()
                    sync?.trigger()
                }
        }
    }

    /**
     * A trigger from outside (pull-to-refresh, network back, own writes); ignored without a verified session. A restored
     * session that is not verified yet asks `GET /server` again instead (network back).
     */
    fun trigger() {
        val sync = mutableCurrent.value
        if (sync != null) sync.trigger() else if (unverified(sessions.value)) askAgain()
    }

    /** A restored session not verified yet. */
    private fun unverified(state: SessionState) = (state as? SessionState.Connected)?.verified == false

    /** Outside the flows: a verification that ends must not be cancelled by the state change it publishes. */
    private fun askAgain() { scope.launch { reverify() } }
}
