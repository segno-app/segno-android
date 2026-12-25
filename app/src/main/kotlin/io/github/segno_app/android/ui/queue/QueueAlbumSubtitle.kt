package io.github.segno_app.android.ui.queue

import io.github.segno_app.core.library.CollectionLength
import io.github.segno_app.core.playback.QueueEntry

private const val NBSP = " "

/**
 * The part of the album header subtitle after the artist: " · 2026 · 53m" (year and length ([CollectionLength]), each with
 * its separator, are omitted when unknown or zero, like macOS). Non-breaking spaces keep the dots attached.
 */
internal fun albumSubtitleTail(year: Int?, totalMs: Long): String =
    (if (year != null && year > 0) "$NBSP·$NBSP$year" else "") + (CollectionLength.ofMs(totalMs)?.let { "$NBSP·$NBSP$it" } ?: "")

internal fun albumSubtitleSpoken(artist: String, year: Int?, totalMs: Long): String =
    listOfNotNull(artist, year?.takeIf { it > 0 }?.toString(), CollectionLength.spokenMs(totalMs)).joinToString(", ")

internal fun albumYear(entries: List<QueueEntry>): Int? = entries.firstNotNullOfOrNull { it.year?.takeIf { y -> y > 0 } }
