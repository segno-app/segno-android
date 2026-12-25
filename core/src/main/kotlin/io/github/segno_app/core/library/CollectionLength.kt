package io.github.segno_app.core.library

/**
 * The one length text of an album, disc, playlist, queue or run of songs (the short form everywhere, so
 * both apps show the same number). It follows the Mac's `formatCollectionDuration` (the Mac app's `ContentView.swift`)
 * as changed for the Now Playing header: rounded to the nearest minute, at least "1m"; "45m",
 * "1h 18m", "1h 0m"; nothing (null) when there is no length, so the caller leaves the part out. (The earlier rule cut
 * down to the whole minute.) Track times ("3:46") are not this.
 */
object CollectionLength {
    /** "45m", "1h 18m"; null for 0 or less. */
    fun of(seconds: Long): String? = ofMs(seconds * 1000)

    fun of(seconds: Int): String? = of(seconds.toLong())

    /** [of] for a sum of track lengths in milliseconds. */
    fun ofMs(ms: Long): String? = minutes(ms)?.let { m -> if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m" }

    /** [ofMs] spelled out for TalkBack, the same number: "45 minutes", "1 hour 18 minutes", "1 hour 0 minutes"; null for 0 or less. */
    fun spokenMs(ms: Long): String? = minutes(ms)?.let { m ->
        if (m >= 60) "${count(m / 60, "hour")} ${count(m % 60, "minute")}" else count(m, "minute")
    }

    fun spoken(seconds: Long): String? = spokenMs(seconds * 1000)

    fun spoken(seconds: Int): String? = spoken(seconds.toLong())

    /** The Mac's `max(1, (seconds + 30) / 60)`: the nearest minute, at least 1. */
    private fun minutes(ms: Long): Long? = if (ms <= 0) null else maxOf(1, (ms + 30_000) / 60_000)

    private fun count(n: Long, unit: String) = "$n $unit" + if (n == 1L) "" else "s"
}
