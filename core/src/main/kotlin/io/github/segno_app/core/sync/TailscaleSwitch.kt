package io.github.segno_app.core.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app switches Tailscale, if the user [allowed] it (off by default). When the app needs the server ([ensure]) and no VPN is up,
 * the server is tried directly; no answer: Tailscale's connect command, then up to [waitMs] for a VPN network. When the app
 * goes idle ([idle]) the tunnel goes off again, but only one the app turned on: a tunnel the user started is never touched.
 *
 * [probe]: one `GET /health`; true when it answered, null with no session (nothing to do). [send]: Tailscale's
 * connect (true) or disconnect (false) broadcast; false when Tailscale is not installed (nothing happens, as before).
 *
 * One failed probe is not enough. After it, a default network
 * not yet validated gets up to [validationMs] to become so, then a second probe; only a second failure switches on
 * (a Wi-Fi where Segno is really unreachable, a hotel, still switches on, a few seconds later). [validated]: the default
 * network is validated; [networkType]: its transport for the log line ("wifi", "cellular", ...; never a host). [log]:
 * one line per connect or disconnect the app sends, with the reason (the battery log; nothing in release builds).
 */
class TailscaleSwitch(
    private val vpnActive: () -> Boolean,
    private val probe: suspend () -> Boolean?,
    private val send: (connect: Boolean) -> Boolean,
    private val allowed: suspend () -> Boolean = { true },
    private val validated: () -> Boolean = { true },
    private val networkType: () -> String = { "unknown" },
    private val log: (String) -> Unit = {},
    /** A default network exists (airplane mode, a dead zone: none); without one there is nothing to tunnel over. */
    private val hasNetwork: () -> Boolean = { true },
    private val validationMs: Long = VALIDATION_MS,
    private val probeMs: Long = PROBE_MS,
    private val waitMs: Long = WAIT_MS,
    private val pollMs: Long = POLL_MS,
) {
    private val lock = Mutex()
    @Volatile private var turnedOn = false
    /** The app went idle while [ensure] was still probing: a tunnel that ensure turns on goes off at its end. */
    @Volatile private var idleWhileEnsuring = false

    /** Returns once the server should be reachable, or after the wait; the callers' own budgets start after it. */
    suspend fun ensure() = lock.withLock {
        idleWhileEnsuring = false
        try { connectIfNeeded() } finally { if (idleWhileEnsuring) { idleWhileEnsuring = false; off("idle while connecting") } }
    }

    private suspend fun connectIfNeeded() {
        if (!allowed() || vpnActive()) return
        // No VPN now: a tunnel the app turned on went down on its own; a later one is not the app's unless sent below.
        turnedOn = false
        if (!hasNetwork()) return
        if (answers()) return
        // Right after a wake or a network change the network may not carry traffic yet: wait for it, then ask once more.
        if (!validated()) withTimeoutOrNull(validationMs) { while (!validated()) delay(pollMs) }
        if (answers()) return
        if (!send(true)) return
        turnedOn = true
        log("tailscale connect: probe failed twice (${networkType()})")
        withTimeoutOrNull(waitMs) { while (!vpnActive()) delay(pollMs) }
    }

    /** No session (null) counts as answered: nothing to reach. No answer within probeMs, or a failure: not reachable. */
    private suspend fun answers(): Boolean = try { withTimeoutOrNull(probeMs) { probe() ?: true } ?: false }
        catch (e: CancellationException) { throw e } catch (_: Exception) { false }

    /** The app is idle (paused and in the background, the playback service stops itself): off, if the app turned it on. */
    fun idle() { if (lock.isLocked) idleWhileEnsuring = true; off("idle") }

    /** The app is wanted again (on screen): an idle seen while [ensure] ran no longer turns its tunnel off. */
    fun wanted() { idleWhileEnsuring = false }

    private fun off(reason: String) {
        if (!turnedOn) return
        turnedOn = false
        if (send(false)) log("tailscale disconnect: $reason (${networkType()})")
    }

    /**
     * The default network just became Wi-Fi: off, if the app turned it on (a tunnel the user started, in a
     * hotel for instance, is left alone). No SSID or place check. If Segno can't be reached directly on that Wi-Fi, the
     * next [ensure] turns it on again (and only a later switch to Wi-Fi turns it off).
     */
    fun wifiBecameDefault() = off("wifi became default")

    companion object {
        const val PROBE_MS = 1_000L
        /** How long a not-yet-validated network gets before the second probe. */
        const val VALIDATION_MS = 3_000L
        const val WAIT_MS = 10_000L
        const val POLL_MS = 250L
    }
}
