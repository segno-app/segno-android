package io.github.segno_app.android.ui.album

import io.github.segno_app.android.ui.common.spokenDuration
import io.github.segno_app.android.ui.offline.PhonePick
import io.github.segno_app.android.ui.player.playbackTime
import io.github.segno_app.core.model.AlbumResume
import io.github.segno_app.core.model.Song

/**
 * The one rule for offering Resume album, on the album page (Continue and the resume row) and in the album ⋮
 * sheet. Returns the position of [resumeSongId] in [songIds], or -1 when there is nothing to resume: no resume point, the
 * album is the one playing now ([currentMediaId] is one of its tracks), or offline ([here] non-null) the resume track
 * isn't on the phone.
 */
internal fun albumResumeIndex(songIds: List<String>, resumeSongId: String?, currentMediaId: String?, here: ((String) -> Boolean)?): Int {
    if (resumeSongId == null) return -1
    if (currentMediaId != null && songIds.any { "song/$it" == currentMediaId }) return -1
    if (here != null && !here(resumeSongId)) return -1
    return songIds.indexOf(resumeSongId)
}

/**
 * Wide-layouts §2 ("Start at the saved position"): where Continue starts the song [pick] starts on, by the rule
 * the car shares ([AlbumResume.startMs]): offline the pick may have moved on to another song (the resume track left the
 * phone meanwhile), which then starts at 0:00 like any other start.
 */
internal fun albumResumeStartMs(pick: PhonePick<Song>, resumeSongId: String, positionMs: Long): Long =
    AlbumResume.startMs(resumeSongId, positionMs, pick.items.getOrNull(pick.start)?.id)

/**
 * Wide-layouts §2: the point Continue offers (the page's button and resume row, the ⋮ sheet's Resume album and "Play from
 * start"): [resume] when [albumResumeIndex] found its song ([resumeIndex] ≥ 0) and it lies past the album's very start
 * ([AlbumResume.fraction] of [songCount] above 0, the cover pie's number). Null: plain Play.
 */
internal fun continuePoint(resume: AlbumResume?, resumeIndex: Int, songCount: Int): AlbumResume? =
    resume?.takeIf { resumeIndex >= 0 && it.fraction(songCount) > 0f }

/** Below one second a point is shown as the song's start (a time label shows whole seconds): no "x of y", no "at". */
private const val SHOWN_FROM_MS = 1_000L

/**
 * Wide-layouts §2: the resume row's duration column, "1:09 of 5:01"; null before 0:01 or without the song's length (the row
 * shows its plain duration).
 */
internal fun resumeRowTime(positionMs: Long, songMs: Long): String? =
    if (positionMs < SHOWN_FROM_MS || songMs <= 0) null else "${playbackTime(positionMs)} of ${playbackTime(songMs)}"

/** TalkBack for [resumeRowTime]: "1 minute 9 seconds of 5 minutes 1 second, paused here". */
internal fun resumeRowSpoken(positionMs: Long, songMs: Long): String =
    "${spoken(positionMs)} of ${spoken(songMs)}, paused here"

/**
 * TalkBack for the Continue button: "Continue album, song 3, Rope Bridge, at 1 minute 9 seconds" ([number] is the song's
 * place in the album). Before 0:01 (an earlier song finished) without the "at" part, as the row.
 */
internal fun continueDescription(number: Int, title: String, positionMs: Long): String =
    "Continue album, song $number, $title" + if (positionMs >= SHOWN_FROM_MS) ", at ${spoken(positionMs)}" else ""

private fun spoken(ms: Long): String = spokenDuration(ms.coerceAtLeast(0) / 1000).orEmpty()
