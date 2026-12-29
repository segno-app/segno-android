package io.github.segno_app.core.connect

/**
 * True when Segno gave no answer (network failure / timeout status 0, or gateway 502/503/504),
 * signaling mobile offline fallback.
 */
fun playsLocallyWithoutAnswer(o: Outcome): Boolean =
    o is Outcome.Failed && (o.status == 0 || o.status in 502..504)
