package io.github.segno_app.core.connect

/**
 * Segno gave no answer to a command: nothing came back (status 0), or a proxy in
 * front of a stopped Segno answered 502/503/504. Then Play and a new start play on this phone, the offline fallback
 * (ADR-017), holder or not: with a network up and Segno unreachable `Reachability` stays ONLINE, so the plain offline
 * path is not taken.
 */
fun playsLocallyWithoutAnswer(o: Outcome): Boolean = o is Outcome.Failed && (o.status == 0 || o.status in 502..504)

/**
 * Music this phone started without Segno (the no-answer fallback) stays the phone's own
 * until it is handed over, also while paused, so a pause does not give way to the old live queue while Segno is still
 * unreachable. Main thread.
 */
class OwnMusic {
    /** Own music started without Segno and not handed over yet. */
    var startedWithoutSegno = false
        private set

    fun started() { startedWithoutSegno = true }

    /** The engine plays (or holds, paused) the phone's own music: Connect stands back ([playing]: the engine plays). */
    fun own(playing: Boolean, holding: Boolean): Boolean = !holding && (playing || startedWithoutSegno)

    /**
     * Segno answers again (a fresh `GET /live` on the socket, or reachability back). True: hand the playing music over
     * (then [handedOver]). Not playing: it gives way, the live queue shows (as for paused offline music before).
     */
    fun segnoBack(playing: Boolean, holding: Boolean): Boolean {
        if (holding || !playing) { startedWithoutSegno = false; return false }
        return true
    }

    fun handedOver() { startedWithoutSegno = false }
}

/**
 * The first live view of each socket opening (Segno answers again, the hand-over moment),
 * seen once per [LiveState.opens]. A collector can miss the catching-up state in between (a StateFlow conflates, a
 * `collectLatest` is cancelled while it resolves songs); the counter cannot be missed. Main thread.
 */
class FreshViews {
    private var handled = -1L
    fun fresh(s: LiveState): Boolean {
        if (s.catchingUp || s.stale || s.opens == handled) return false
        handled = s.opens
        return true
    }
}
