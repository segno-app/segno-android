package io.github.segno_app.core.queues

import io.github.segno_app.core.connect.LastPlayer
import io.github.segno_app.core.segno.DeviceHeader
import io.github.segno_app.core.segno.epochMs

// The words and marks the Queues list
// shows. Pure: no
// Android, no clock of its own. Every time is on the server's clock ([nowMs] is the server's now, from the read's
// `Segno-Server-Time`; Segno's timestamps are RFC 3339 UTC, §2.10). Mac reference: `QueueManagement.swift` (`QueuePlace`,
// `queueStrip`, `nowPlayingQueuePlace`) with the mockup's wording ("5 min ago").

/**
 * A2: what a tap on a row does. [OPEN] sends `OPEN_QUEUE`; [NEEDS_SERVER] (S5) says [QueueWords.NEEDS_SERVER]; [NOTHING]
 * for the current row and a queue another device plays.
 */
enum class RowTap { NOTHING, OPEN, NEEDS_SERVER }

/** A2: one cover of a row's strip: an album run of the queue (a picture only: the row is the one tap). */
data class StripCover(val albumId: String, val coverId: String?, val played: Boolean, val resume: Boolean)

/** A2 / S5: one row of the Queues list. */
data class QueueRow(
    val queueId: String,
    /**
     * A playlist's queue (`playlistId`): the queue's name (BP-Q-04). Any other: the album it resumes in (a run of one
     * song: that song's title), else "Queue".
     */
    val title: String,
    /** The row's second line: "48 songs · Mac · 2 hours ago", "Playing on Mac · 31 songs", … */
    val detail: String,
    val strip: List<StripCover>,
    /** Accent title and a check. */
    val current: Boolean,
    /** Finished (the whole row at 50 %, Mac queue-display spec §1.2), or offline and not the current one. */
    val dimmed: Boolean,
    val tap: RowTap,
    /** The queue ended: no resume ring and nothing dimmed as played in its strip. */
    val finished: Boolean = false,
    /** Another device holds it: its device id (the glyph from its `kind`) and the "Playing on X" part of [detail]. */
    val playingElsewhereOn: String? = null,
    val holderDeviceId: String? = null,
)

/** S5: the list's header while offline. */
data class OfflineHeader(val title: String, val body: String)

object QueueWords {
    const val NEEDS_SERVER = "Needs the server"
    const val COULD_NOT_OPEN = "Could not open the queue"
    private const val MIN = 60_000L
    private const val HOUR = 60 * MIN
    private const val DAY = 24 * HOUR

    /** "now", "1 minute ago", "5 minutes ago", "1 hour ago", "2 hours ago", "yesterday", "3 days ago"; a [thenMs] after [nowMs] is "now". */
    fun ago(thenMs: Long, nowMs: Long): String {
        val d = (nowMs - thenMs).coerceAtLeast(0)
        return when {
            d < MIN -> "now"
            d < HOUR -> (d / MIN).let { if (it == 1L) "1 minute ago" else "$it minutes ago" }
            d < DAY -> (d / HOUR).let { if (it == 1L) "1 hour ago" else "$it hours ago" }
            d < 2 * DAY -> "yesterday"
            else -> "${d / DAY} days ago"
        }
    }

    /** A2: the strip from Segno's `runs` and the queue's `currentIndex` (Mac `queueStrip`), one cover per album run. */
    fun strip(runs: List<QueueRun>, currentIndex: Int): List<StripCover> {
        val albums = albumRuns(runs)
        val resume = resumeAt(albums, currentIndex)
        return albums.mapIndexed { i, run -> StripCover(run.albumId!!, run.cover?.id, played = i < resume, resume = i == resume) }
    }

    /**
     * The queue's album runs (§7.9.15 album run rule, which decides the strip and the title) from Segno's `runs`: since
     * `queues: 8` those are album blocks and single songs (BP-Q-07), so neighbouring runs of one album join again.
     * Missing songs (no album) are left out.
     */
    internal fun albumRuns(runs: List<QueueRun>): List<QueueRun> = buildList {
        for (run in runs) {
            if (run.albumId == null) continue
            val last = lastOrNull()
            if (last != null && last.albumId == run.albumId && last.start + last.count == run.start)
                set(lastIndex, last.copy(count = last.count + run.count, title = null))
            else add(run)
        }
    }

    /** The album run the queue resumes in: the one holding [currentIndex], else the next one, else the last. */
    private fun resumeAt(albums: List<QueueRun>, currentIndex: Int): Int =
        albums.indexOfFirst { it.start + it.count > currentIndex }.takeIf { it >= 0 } ?: albums.lastIndex

    /**
     * A2 / S5: the list's rows in the server's order (last played first, §7.2), DJ queues left out (§10.1). [deviceId] is
     * this device's Segno device id, [currentQueueId] the queue the player shows, [playingHere] the player plays it,
     * [online] false for S5. [lastPlayer]: the live view's (§7.9.3), for the current (live) queue's row.
     */
    fun rows(snapshot: QueueList.Snapshot, deviceId: String, currentQueueId: String?, playingHere: Boolean, online: Boolean,
        nowMs: Long, lastPlayer: LastPlayer? = null): List<QueueRow> = snapshot.queues
        .filter { it.station.isNullOrEmpty() }
        .map { row(it, deviceId, currentQueueId, playingHere, online, snapshot.serverTimeMs, nowMs, lastPlayer) }

    private fun row(q: SegnoQueue, deviceId: String, currentQueueId: String?, playingHere: Boolean, online: Boolean,
        listedAtMs: Long?, nowMs: Long, lastPlayer: LastPlayer?): QueueRow {
        val current = q.id == currentQueueId
        val songs = songs(q.itemCount)
        val holder = q.lease?.takeIf { it.deviceId != null && it.deviceId != deviceId }
        val who = q.playedBy ?: q.updatedBy
        val whenMs = (q.playedAt ?: q.updatedAt)?.let(::epochMs)
        fun where(time: Long?) = listOfNotNull(songs, placeName(who, deviceId, capital = true), time?.let { ago(it, nowMs) }).joinToString(" · ")
        val elsewhere = holder?.takeIf { online }?.let { "Playing on ${otherName(it.deviceName, capital = false)}" }
        // §7.9.3: the live queue paused or dropped on another device says so, with since when.
        val left = lastPlayer?.takeIf { current && online && it.shownState != LastPlayer.PLAYING }?.let { lastPlayerLine(it, deviceId, nowMs) }
        val detail = when {
            q.finished -> "$songs · Finished on ${placeName(who, deviceId, capital = false)}"
            current && playingHere -> "$songs · Playing on ${DeviceHeader.ownLabel(capital = false)}"
            elsewhere != null && left == null -> "$elsewhere · $songs" // Paused inside its lease says so
            left != null -> "$songs · $left"
            // S5: a lease seen at the read means nothing now: where it was, as of the read.
            holder != null -> listOfNotNull(songs, otherName(holder.deviceName, capital = true),
                (listedAtMs ?: whenMs)?.let { ago(it, nowMs) }).joinToString(" · ")
            else -> where(whenMs)
        }
        // "Switching": a queue another device plays is not offered: it shows, greyed out.
        // Connect §2.5: any queue can be picked (`switch`); it plays where Play goes, also one another device plays.
        val tap = when { current -> RowTap.NOTHING; !online -> RowTap.NEEDS_SERVER; else -> RowTap.OPEN }
        return QueueRow(q.id, title(q), detail, strip(q.runs.orEmpty(), q.currentIndex), current,
            dimmed = q.finished || (!online && !current), tap = tap, finished = q.finished,
            playingElsewhereOn = elsewhere, holderDeviceId = holder?.deviceId)
    }

    /**
     * A playlist's queue (`playlistId`): its name, the playlist's (BP-Q-04). Any other: the album it resumes in (a run of
     * one song: that song's title), else "Queue" (never its name, §7.9.15).
     */
    private fun title(q: SegnoQueue): String {
        if (!q.playlistId.isNullOrEmpty()) q.name.trim().takeIf { it.isNotEmpty() }?.let { return it }
        val albums = albumRuns(q.runs.orEmpty())
        val run = albums.getOrNull(resumeAt(albums, q.currentIndex)) ?: return "Queue"
        // A blank title or album name from Segno is no title (the first row of a DJ-continued queue showed an empty line).
        return (if (run.count == 1) run.title?.takeIf { it.isNotBlank() } else null) ?: run.albumName?.takeIf { it.isNotBlank() } ?: "Queue"
    }

    /**
     * Mac queue-display spec §1.3 (Mac `queueStripWindow`): which covers of a strip of [count] show in
     * [capacity] places. All when they fit; else one before the resume cover at most (none when it is the first), then
     * as many after it as fit, and near the end the room left is filled with earlier covers, so the window ends on the
     * last one; a finished queue from its first cover. Not a scroller: [start] until [end] (exclusive), whole covers only.
     */
    data class StripWindow(val start: Int, val end: Int)

    fun stripWindow(count: Int, resume: Int, finished: Boolean, capacity: Int): StripWindow {
        val places = maxOf(1, capacity)
        if (count <= places) return StripWindow(0, maxOf(0, count))
        val start = if (finished) 0 else minOf(maxOf(0, resume.coerceIn(0, count - 1) - 1), count - places)
        return StripWindow(start, start + places)
    }

    /** The compact row's cover tiles and the room between them (Mac spec §1.2's 30 / 4 pt, on Android 26 / 4 dp). */
    const val COVER_DP = 26f
    const val COVER_GAP_DP = 4f
    /** The compact row's text column keeps at least this at font scale 1 (line two, "48 songs · Mac · 2 hours ago", whole on a phone). */
    const val TEXT_MIN_DP = 200f
    /** At most this many covers, as the Mac's fixed popover holds (about 6 beside its title); a wide sheet gives the rest to the title. */
    const val MAX_COVERS = 6
    /** Between the text column and the covers. */
    const val TEXT_GAP_DP = 12f

    /**
     * The compact Queues row: how many whole covers fit beside the text in a row content [widthDp]
     * wide, the text keeping [TEXT_MIN_DP] times the [fontScale] (its lines are in sp); at least 1, at most
     * [MAX_COVERS]. The covers end on the row's edge, the text takes the rest, so no cut cover, no fade and no gap is
     * left at the edge.
     */
    fun stripFit(widthDp: Float, fontScale: Float = 1f): Int =
        ((widthDp - TEXT_MIN_DP * fontScale - TEXT_GAP_DP + COVER_GAP_DP) / (COVER_DP + COVER_GAP_DP)).toInt().coerceIn(1, MAX_COVERS)

    private fun songs(n: Int) = when (n) { 0 -> "Empty"; 1 -> "1 song"; else -> "$n songs" }

    private fun placeName(who: DeviceRef?, deviceId: String, capital: Boolean): String =
        if (who?.deviceId != null && who.deviceId == deviceId) DeviceHeader.ownLabel(capital)
        else otherName(who?.deviceName, capital)

    private fun otherName(name: String?, capital: Boolean): String =
        name?.takeIf { it.isNotBlank() } ?: if (capital) "Another device" else "another device"

    /** S5: the header, with the age of the last read ([listedAtMs] = its server time). */
    fun offlineHeader(listedAtMs: Long?, nowMs: Long): OfflineHeader = OfflineHeader("Offline · the current queue keeps playing",
        "The other queues need the server." + (listedAtMs?.let { " Listed as of ${ago(it, nowMs)}." } ?: ""))

    /**
     * §7.9.3 the live queue's last player, display only: "Playing on Mac", "Paused on Mac · 5 minutes
     * ago", "Mac lost connection · 5 minutes ago" (under a minute without the time). Null for this device, for no last
     * player and when its state is not known. [nowMs] is the server's now.
     */
    fun lastPlayerLine(p: LastPlayer?, deviceId: String, nowMs: Long): String? {
        if (p == null || p.deviceId == deviceId) return null
        val name = otherName(p.deviceName, capital = false)
        val time = p.since?.let(::epochMs)?.takeIf { nowMs - it >= MIN }?.let { " · ${ago(it, nowMs)}" }.orEmpty()
        return when (p.shownState ?: return null) {
            LastPlayer.PLAYING -> "Playing on $name"
            LastPlayer.DROPPED -> "${otherName(p.deviceName, capital = true)} lost connection$time"
            else -> "Paused on $name$time"
        }
    }
}
