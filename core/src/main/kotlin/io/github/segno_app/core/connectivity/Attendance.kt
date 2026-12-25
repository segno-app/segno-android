package io.github.segno_app.core.connectivity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * ADR-015 §9: Reachability's `attended`: the app is visible, playing, or a car is
 * browsing. A car is connected only while driving (the phone usually charges then), so its dead zone may count failures
 * and turn the link UNREACHABLE, which switches the car to the phone's music.
 */
object Attendance {
    fun attended(visible: Boolean, playing: Boolean, carBrowsing: Boolean): Boolean = visible || playing || carBrowsing

    fun flow(scope: CoroutineScope, visible: StateFlow<Boolean>, playing: StateFlow<Boolean>,
        carBrowsing: StateFlow<Boolean>): StateFlow<Boolean> =
        combine(visible, playing, carBrowsing, ::attended)
            .stateIn(scope, SharingStarted.Eagerly, attended(visible.value, playing.value, carBrowsing.value))
}

/**
 * Whether a car is browsing. Android Auto browses through Media3's legacy bridge,
 * which never reports a disconnect, so a car counts as browsing for [windowMs] after the car host's last library request
 * ([request]) instead. One timer per request burst, no polling. [nowMs] is a monotonic clock (elapsed realtime).
 */
class CarBrowsing(
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    val windowMs: Long = WINDOW_MS,
) {
    private val state = kotlinx.coroutines.flow.MutableStateFlow(false)
    val browsing: StateFlow<Boolean> = state
    /** [nowMs] at the last car request, null before the first one. */
    @Volatile var lastRequestAtMs: Long? = null
        private set
    private var expiry: kotlinx.coroutines.Job? = null

    fun request() = synchronized(this) {
        lastRequestAtMs = nowMs()
        state.value = true
        if (expiry != null) return@synchronized   // the running timer reads the new time
        expiry = scope.launch {
            while (true) {
                val left = synchronized(this@CarBrowsing) {
                    val left = (lastRequestAtMs ?: 0L) + windowMs - nowMs()
                    if (left <= 0) { state.value = false; expiry = null }
                    left
                }
                if (left <= 0) break
                kotlinx.coroutines.delay(left)
            }
        }
    }

    companion object {
        /** Five minutes after the car host's last library request. */
        const val WINDOW_MS = 5 * 60_000L
    }
}
