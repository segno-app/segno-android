package io.github.segno_app.core.queues

import io.github.segno_app.core.segno.DeviceHeader
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spec §10 "Queues list": the words and marks of the Queues list (A2) and offline (S5); a queue another device plays is
 * not offered. Wording as in the spec and the Mac's `QueueManagement.swift` (`QueuePlace`, `queueStrip`,
 * `nowPlayingQueuePlace`). Every time is on the server's clock:
 * [NOW] is the read's server time, the queues' `playedAt` / `updatedAt` are Segno's (§2.10), the phone's clock is never used.
 */
class QueueWordsTest {
    private companion object {
        const val PHONE = "dev-phone"
        const val MAC = "dev-mac"
        const val MIN = 60_000L
        const val HOUR = 60 * MIN
        const val DAY = 24 * HOUR
        val NOW: Long = Instant.parse("2026-11-21T20:00:00Z").toEpochMilli()
    }

    private fun at(msBefore: Long) = Instant.ofEpochMilli(NOW - msBefore).toString()
    private fun phone() = DeviceRef(PHONE, "Pixel 9")
    private fun mac() = DeviceRef(MAC, "Mac")
    private fun leaseOf(by: DeviceRef) = Lease(deviceId = by.deviceId, deviceName = by.deviceName, expiresAt = at(-MIN))
    private fun run(album: String, start: Int, count: Int, title: String? = null) =
        QueueRun(album, "Album $album", "Artist", QueueRun.RunCover("cover-$album"), start, count, title)

    private fun queue(id: String, songs: Int, playedBy: DeviceRef? = null, playedAgo: Long? = null, lease: Lease? = null,
        finished: Boolean = false, updatedBy: DeviceRef? = playedBy, updatedAgo: Long = playedAgo ?: HOUR,
        runs: List<QueueRun> = listOf(run("$id-a", 0, songs)), currentIndex: Int = 0, station: String? = null) =
        SegnoQueue(id = id, name = "Name $id", itemCount = songs, currentIndex = currentIndex, version = 1, finished = finished,
            playedBy = playedBy, playedAt = playedAgo?.let(::at), lease = lease, updatedBy = updatedBy, updatedAt = at(updatedAgo),
            runs = runs, station = station)

    /** The mockup's A2 scenario, in the server's order (last played first). */
    private fun scenario() = QueueList.Snapshot(listOf(
        queue("quiet", 17, phone(), 0, lease = leaseOf(phone())),
        queue("copper", 31, mac(), 10 * MIN, lease = leaseOf(mac())),
        queue("velvet", 48, mac(), 2 * HOUR),
        queue("seven", 11, phone(), 26 * HOUR),
        queue("paper", 19, mac(), 30 * HOUR, finished = true),
    ), serverTimeMs = NOW)

    private fun rowsOf(snapshot: QueueList.Snapshot = scenario(), current: String? = "quiet", playingHere: Boolean = true,
        online: Boolean = true, now: Long = NOW) = QueueWords.rows(snapshot, PHONE, current, playingHere, online, now)

    // ---- relative time ----

    @Test fun agoUsesTheMockupsWordingOnTheServersClock() {
        assertEquals("now", QueueWords.ago(NOW, NOW))
        assertEquals("now", QueueWords.ago(NOW - 59_999, NOW))
        assertEquals("1 minute ago", QueueWords.ago(NOW - MIN, NOW))
        assertEquals("5 minutes ago", QueueWords.ago(NOW - 5 * MIN - 30_000, NOW))
        assertEquals("59 minutes ago", QueueWords.ago(NOW - HOUR + 1, NOW))
        assertEquals("1 hour ago", QueueWords.ago(NOW - HOUR, NOW))
        assertEquals("2 hours ago", QueueWords.ago(NOW - 2 * HOUR - 10 * MIN, NOW))
        assertEquals("23 hours ago", QueueWords.ago(NOW - DAY + 1, NOW))
        assertEquals("yesterday", QueueWords.ago(NOW - DAY, NOW))
        assertEquals("yesterday", QueueWords.ago(NOW - 2 * DAY + 1, NOW))
        assertEquals("2 days ago", QueueWords.ago(NOW - 2 * DAY, NOW))
        assertEquals("13 days ago", QueueWords.ago(NOW - 13 * DAY, NOW))
    }

    /** Mac `min(date, now)`: a server time a little ahead of the read's (another Segno node, rounding) is "now", never "in 1 min". */
    @Test fun aTimeAfterNowIsNow() {
        assertEquals("now", QueueWords.ago(NOW + 5 * MIN, NOW))
    }

    // ---- device icon (S3) ----

    // ---- the strip (A2) ----

    /** Mac `queueStrip`: one cover per album run, played ones dimmed, the run of `currentIndex` ringed; runs of missing songs left out. */
    @Test fun stripDimsPlayedCoversAndRingsTheResumeCover() {
        val runs = listOf(run("a0", 0, 3), run("a1", 3, 2), QueueRun(null, start = 5, count = 1), run("a2", 6, 4))
        assertEquals(listOf(
            StripCover("a0", "cover-a0", played = true, resume = false),
            StripCover("a1", "cover-a1", played = false, resume = true),
            StripCover("a2", "cover-a2", played = false, resume = false),
        ), QueueWords.strip(runs, currentIndex = 4))
    }

    @Test fun stripResumesAtTheNextAlbumWhenTheCurrentSongIsMissingAndAtTheLastPastTheEnd() {
        val runs = listOf(run("a0", 0, 3), QueueRun(null, start = 3, count = 1), run("a2", 4, 4))
        assertEquals(listOf(true, false), QueueWords.strip(runs, currentIndex = 3).map { it.played })
        assertEquals(listOf(false, true), QueueWords.strip(runs, currentIndex = 3).map { it.resume })
        assertEquals(listOf(false, true), QueueWords.strip(runs, currentIndex = 99).map { it.resume })
        assertEquals(emptyList<StripCover>(), QueueWords.strip(emptyList(), currentIndex = 0))
    }

    // ---- the rows (A2) ----

    @Test fun rowTextForEachStateAsTheMockup() {
        val rows = rowsOf()
        assertEquals(listOf(
            "17 songs · Playing on this phone",
            "Playing on Mac · 31 songs",
            "48 songs · Mac · 2 hours ago",
            "11 songs · This phone · yesterday",
            "19 songs · Finished on Mac",
        ), rows.map { it.detail })
    }

    /** §7.2 orders `GET /queues` (playedAt desc, never played by updatedAt); the client never re-sorts by timestamps (§2: no client clock ordering). */
    @Test fun rowsKeepTheServersOrderLastPlayedFirst() {
        assertEquals(listOf("quiet", "copper", "velvet", "seven", "paper"), rowsOf().map { it.queueId })
        val reversed = scenario().let { it.copy(queues = it.queues.reversed()) }
        assertEquals(listOf("paper", "seven", "velvet", "copper", "quiet"), rowsOf(reversed).map { it.queueId })
    }

    @Test fun theCurrentQueueHasTheCheckAndATapDoesNothing() {
        val rows = rowsOf()
        assertEquals(listOf(true, false, false, false, false), rows.map { it.current })
        assertEquals(RowTap.NOTHING, rows[0].tap)
        // The live queue keeps its mark while paused (the Mac shows none then).
        assertEquals(listOf(true, false, false, false, false), rowsOf(playingHere = false).map { it.current })
    }

    /** §7.7: a finished queue is dimmed and plays again from its start on a tap, on purpose. */
    @Test fun finishedIsDimmedAndStillOpens() {
        val rows = rowsOf()
        assertEquals(listOf(false, false, false, false, true), rows.map { it.dimmed })
        assertEquals(RowTap.OPEN, rows[4].tap)
    }

    /** Mac queue-display spec §1.5: a queue another device plays says "Playing on <device>" (accent), not dimmed, pickable. */
    @Test fun aQueueHeldByAnotherDeviceSaysWhereAndIsPickable() {
        val held = rowsOf()[1]
        assertEquals("Playing on Mac · 31 songs", held.detail)
        assertEquals("Playing on Mac", held.playingElsewhereOn)
        assertFalse(held.dimmed)
        assertEquals(RowTap.OPEN, held.tap)
        assertFalse(held.current)
    }

    /** "Rule 10 in the list": a queue that ended here. */
    @Test fun finishedOnThisPhone() {
        val snapshot = QueueList.Snapshot(listOf(queue("quiet", 17, phone(), 5 * MIN, finished = true)), NOW)
        val row = rowsOf(snapshot, current = null, playingHere = false).single()
        assertEquals("17 songs · Finished on this phone", row.detail)
        assertTrue(row.dimmed)
    }

    /** "Play on an album page": the queue left here a moment ago is a paused row ("This phone · now"). */
    @Test fun aQueueJustLeftHereReadsThisPhoneNow() {
        val snapshot = QueueList.Snapshot(listOf(queue("seven", 11, phone(), 0, lease = leaseOf(phone())),
            queue("quiet", 17, phone(), 20_000)), NOW)
        assertEquals(listOf("11 songs · Playing on this phone", "17 songs · This phone · now"),
            rowsOf(snapshot, current = "seven").map { it.detail })
    }

    /** A never played queue (no `playedAt`/`playedBy`) reads by its last change (Mac `playedBy ?? updatedBy`). */
    @Test fun aNeverPlayedQueueReadsByItsLastChange() {
        val snapshot = QueueList.Snapshot(listOf(
            queue("new-mac", 5, playedBy = null, updatedBy = mac(), updatedAgo = 3 * MIN),
            queue("new-here", 1, playedBy = null, updatedBy = phone(), updatedAgo = 2 * HOUR),
        ), NOW)
        assertEquals(listOf("5 songs · Mac · 3 minutes ago", "1 song · This phone · 2 hours ago"),
            rowsOf(snapshot, current = null, playingHere = false).map { it.detail })
    }

    /** Two devices may send the same name; "this phone" is decided by the device id, never by the name. */
    @Test fun thisPhoneIsTheDeviceIdNotTheName() {
        val twin = DeviceRef("dev-other", "Pixel 9")
        val snapshot = QueueList.Snapshot(listOf(queue("twin", 4, twin, MIN, lease = leaseOf(twin)), queue("mine", 2, phone(), HOUR)),
            NOW)
        val rows = rowsOf(snapshot, current = null, playingHere = false)
        assertEquals("Playing on Pixel 9 · 4 songs", rows[0].detail)
        assertEquals("another device plays it: picked with switch (Connect)", RowTap.OPEN, rows[0].tap)
        assertEquals("2 songs · This phone · 1 hour ago", rows[1].detail)
    }

    /** Connect spec §2.16: on a tablet (`kind=tablet`) every caption that names this device says "this tablet". */
    @Test fun aTabletCallsItselfThisTablet() {
        try {
            DeviceHeader.kind = "tablet"
            assertEquals(listOf(
                "17 songs · Playing on this tablet",
                "Playing on Mac · 31 songs",
                "48 songs · Mac · 2 hours ago",
                "11 songs · This tablet · yesterday",
                "19 songs · Finished on Mac",
            ), rowsOf().map { it.detail })
            val finished = QueueList.Snapshot(listOf(queue("quiet", 17, phone(), 5 * MIN, finished = true)), NOW)
            assertEquals("17 songs · Finished on this tablet", rowsOf(finished, current = null, playingHere = false).single().detail)
            DeviceHeader.inCar = true
            assertEquals("in the car: its own word", "11 songs · This tablet · yesterday", rowsOf()[3].detail)
        } finally { DeviceHeader.kind = null; DeviceHeader.inCar = false }
    }

    @Test fun anUnnamedDeviceIsAnotherDevice() {
        val anon = DeviceRef("dev-anon", null)
        val snapshot = QueueList.Snapshot(listOf(queue("a", 3, anon, 5 * MIN, lease = leaseOf(anon)), queue("b", 3, anon, 2 * HOUR)),
            NOW)
        assertEquals(listOf("Playing on another device · 3 songs", "3 songs · Another device · 2 hours ago"),
            rowsOf(snapshot, current = null, playingHere = false).map { it.detail })
    }

    /**
     * `queues: 8` (BP-Q-07): Segno's runs are album blocks and single songs; the strip and the title keep the album run
     * rule (§7.9.15), so neighbouring runs of one album are one cover and the album's name.
     */
    @Test fun singleSongRunsOfOneAlbumJoinIntoItsAlbumRun() {
        // Two songs of album a (two single-song runs), then a block of b, then a again after missing songs.
        val runs = listOf(run("a", 0, 1, "Four"), run("a", 1, 1, "Five"), run("b", 2, 3),
            QueueRun(null, start = 5, count = 2), run("a", 7, 1, "Seven"))
        assertEquals(listOf("a" to 2, "b" to 3, "a" to 1), QueueWords.albumRuns(runs).map { it.albumId to it.count })
        assertEquals(listOf("a", "b", "a"), QueueWords.strip(runs, currentIndex = 1).map { it.albumId })
        assertEquals(listOf(true, false, false), QueueWords.strip(runs, currentIndex = 4).map { it.played })
        assertEquals(listOf(false, true, false), QueueWords.strip(runs, currentIndex = 4).map { it.resume })
        // Two touching runs of one album are one album run.
        assertEquals(listOf(6), QueueWords.albumRuns(listOf(run("a", 0, 3), run("a", 3, 3))).map { it.count })
        val snapshot = QueueList.Snapshot(listOf(queue("q1", 8, mac(), HOUR, runs = runs, currentIndex = 1)), NOW)
        assertEquals("the album, not the song", listOf("Album a"), rowsOf(snapshot, current = null).map { it.title })
    }

    /** Only touching runs join: missing songs between two runs of one album keep them apart. */
    @Test fun runsOfOneAlbumJoinOnlyWhenTheyTouch() {
        val apart = listOf(run("a", 0, 3), QueueRun(null, start = 3, count = 2), run("a", 5, 1, "Seven"))
        assertEquals(listOf(3, 1), QueueWords.albumRuns(apart).map { it.count })
        assertEquals(listOf(true, false), QueueWords.strip(apart, currentIndex = 4).map { it.played })
        assertEquals(listOf(false, true), QueueWords.strip(apart, currentIndex = 4).map { it.resume })
        assertEquals(listOf(false, true), QueueWords.strip(apart, currentIndex = 5).map { it.resume })
        fun titleAt(runs: List<QueueRun>, at: Int) =
            rowsOf(QueueList.Snapshot(listOf(queue("q1", 6, mac(), HOUR, runs = runs, currentIndex = at)), NOW), current = null).single().title
        assertEquals("Seven", titleAt(apart, 5))
        val blockThenSingle = listOf(run("a", 0, 3), run("a", 3, 1, "Four"))
        val singleThenBlock = listOf(run("a", 0, 1, "Intro"), run("a", 1, 3))
        assertEquals(listOf(4), QueueWords.albumRuns(blockThenSingle).map { it.count })
        assertEquals(listOf(null), QueueWords.albumRuns(singleThenBlock).map { it.title })
        assertEquals("Album a", titleAt(blockThenSingle, 3))
        assertEquals("Album a", titleAt(singleThenBlock, 0))
    }

    @Test fun theTitleIsTheAlbumTheQueueResumesIn() {
        val runs = listOf(run("a0", 0, 3), run("a1", 3, 2), run("single", 5, 1, title = "A Lone Song"))
        val snapshot = QueueList.Snapshot(listOf(
            queue("q1", 6, mac(), HOUR, runs = runs, currentIndex = 3),
            queue("q2", 6, mac(), HOUR, runs = runs, currentIndex = 5),
            queue("q3", 0, mac(), HOUR, runs = emptyList()),
        ), NOW)
        assertEquals(listOf("Album a1", "A Lone Song", "Queue"), rowsOf(snapshot, current = null).map { it.title })
        assertEquals("Empty", rowsOf(snapshot, current = null)[2].detail.substringBefore(" · "))
    }

    /** A playlist's queue is titled by its name, the playlist's, whatever album it resumes in (BP-Q-04, §7.9.15). */
    @Test fun aPlaylistsQueueIsTitledByItsName() {
        val runs = listOf(run("a0", 0, 3), run("a1", 3, 2))
        val playlist = queue("q1", 5, mac(), HOUR, runs = runs, currentIndex = 3).copy(name = " Setlist ", playlistId = "pl1")
        val snapshot = QueueList.Snapshot(listOf(playlist, playlist.copy(id = "q2", name = " "), playlist.copy(id = "q3", playlistId = null)), NOW)
        assertEquals(listOf("Setlist", "Album a1", "Album a1"), rowsOf(snapshot, current = null).map { it.title })
    }

    /** §10.1: a DJ queue is not a row, even when a read carries it in the list (`station=all`). */
    @Test fun aDjQueueIsNotListed() {
        val station = queue("st", 20, mac(), 20 * MIN, station = "liked")
        val snapshot = QueueList.Snapshot(listOf(queue("velvet", 48, mac(), 2 * HOUR), station), NOW)
        assertEquals(listOf("velvet"), rowsOf(snapshot, current = null).map { it.queueId })
    }

    // ---- offline (S5) ----

    @Test fun offlineEverythingButTheCurrentRowIsDimmedWithoutPlayingOnOrPlayHere() {
        val now = NOW + 12 * MIN
        val rows = rowsOf(online = false, now = now)
        assertEquals(listOf(
            "17 songs · Playing on this phone",
            // A lease seen 12 minutes ago means nothing now: where it was, as of the read.
            "31 songs · Mac · 12 minutes ago",
            "48 songs · Mac · 2 hours ago",
            "11 songs · This phone · yesterday",
            "19 songs · Finished on Mac",
        ), rows.map { it.detail })
        assertEquals(listOf(false, true, true, true, true), rows.map { it.dimmed || it.tap == RowTap.NEEDS_SERVER })
        assertEquals(listOf(RowTap.NOTHING, RowTap.NEEDS_SERVER, RowTap.NEEDS_SERVER, RowTap.NEEDS_SERVER, RowTap.NEEDS_SERVER),
            rows.map { it.tap })
        assertEquals("Needs the server", QueueWords.NEEDS_SERVER)
    }

    @Test fun offlineHeaderSaysHowOldTheListIs() {
        assertEquals(OfflineHeader("Offline · the current queue keeps playing",
            "The other queues need the server. Listed as of 12 minutes ago."), QueueWords.offlineHeader(NOW, NOW + 12 * MIN))
        assertEquals(OfflineHeader("Offline · the current queue keeps playing", "The other queues need the server."),
            QueueWords.offlineHeader(null, NOW))
    }

    // ---- a queue another device plays is not offered ----

    @Test fun aQueueAnotherDevicePlaysIsPlayingOnAndNotTappable() {
        val copper = rowsOf()[1]
        assertEquals("Playing on Mac · 31 songs", copper.detail)
        assertEquals("switch (Connect)", RowTap.OPEN, copper.tap)
        assertEquals("also while the phone is idle", RowTap.OPEN, rowsOf(current = null, playingHere = false)[1].tap)
        assertEquals("a queue nobody plays still opens", RowTap.OPEN, rowsOf()[2].tap)
    }

    /**
     * Mac `QueueManagementTests.stripWindow` (spec §1.3), its cases at
     * capacity 5: all when they fit; else one before the resume cover, the rest after, filled at the end.
     */
    @Test fun theStripWindowAsTheMac() {
        fun window(count: Int, resume: Int, finished: Boolean = false, capacity: Int = 5) =
            QueueWords.stripWindow(count, resume, finished, capacity)
        assertEquals(QueueWords.StripWindow(6, 11), window(20, 7))
        assertEquals("nothing before: the resume cover is first", QueueWords.StripWindow(0, 5), window(20, 0))
        assertEquals("the whole queue fits", QueueWords.StripWindow(0, 3), window(3, 2))
        assertEquals(QueueWords.StripWindow(0, 5), window(5, 4))
        assertEquals("near the end: ends on the last cover", QueueWords.StripWindow(15, 20), window(20, 19))
        assertEquals(QueueWords.StripWindow(15, 20), window(20, 17))
        assertEquals(QueueWords.StripWindow(14, 19), window(20, 15))
        assertEquals("a finished queue shows its first covers", QueueWords.StripWindow(0, 5), window(20, 19, finished = true))
        assertEquals(QueueWords.StripWindow(0, 0), window(0, 0))
        assertEquals("at least one place", 1, window(9, 3, capacity = 0).let { it.end - it.start })
        for (count in 1..30) for (resume in 0 until count) {
            val shown = window(count, resume)
            assertTrue(resume in shown.start until shown.end)
            assertEquals(minOf(count, 5), shown.end - shown.start)
            assertTrue(resume - shown.start <= 1 || shown.end == count)
        }
    }

    /**
     * Whole covers only, as many as fit beside the text's 200 dp minimum times the font scale (12 dp gap, 26 dp covers
     * 4 dp apart), at most 6 as the Mac's popover; the widths are a row's content
     * (window − 2 × 8 dp inset − 2 × 12 dp padding).
     */
    @Test fun theStripFitsWholeCoversBesideTheText() {
        assertEquals("412 dp phone", 5, QueueWords.stripFit(372f))
        assertEquals("360 dp phone", 3, QueueWords.stripFit(320f))
        assertEquals("a tablet's 640 dp sheet: the Mac's 6, the title takes the rest", 6, QueueWords.stripFit(600f))
        assertEquals("never none", 1, QueueWords.stripFit(150f))
        // The minimum is text, so it grows with the font; fewer covers show.
        assertEquals("412 dp phone at font 1.3", 3, QueueWords.stripFit(372f, fontScale = 1.3f))
        assertEquals("412 dp phone at font 2.0", 1, QueueWords.stripFit(372f, fontScale = 2f))
        assertEquals("tablet sheet at font 2.0", 6, QueueWords.stripFit(600f, fontScale = 2f))
        // Below the cap the covers never take the text's minimum, and one more would.
        for (scale in listOf(1f, 1.3f, 2f)) {
            val min = QueueWords.TEXT_MIN_DP * scale
            for (width in (min.toInt() + 38)..900) { // from one cover beside the minimum (26 + 12); below it the one cover squeezes the text
                val n = QueueWords.stripFit(width.toFloat(), scale)
                val strip = n * QueueWords.COVER_DP + (n - 1) * QueueWords.COVER_GAP_DP
                assertTrue("$width at $scale", width - strip - QueueWords.TEXT_GAP_DP >= min)
                assertTrue("$width at $scale", n == QueueWords.MAX_COVERS ||
                    width - (strip + QueueWords.COVER_DP + QueueWords.COVER_GAP_DP) - QueueWords.TEXT_GAP_DP < min)
            }
        }
    }

    // ---- `lastPlayer` (§7.9.3): state and since, display only ----

    private fun last(state: String?, ago: Long, id: String = MAC, name: String? = "Mac") =
        io.github.segno_app.core.connect.LastPlayer(id, name, state = state, since = state?.let { at(ago) })

    @Test fun v028_theLastPlayersLineByItsState() {
        assertEquals("Playing on Mac", QueueWords.lastPlayerLine(last("playing", 5 * MIN), PHONE, NOW))
        assertEquals("Paused on Mac · 5 minutes ago", QueueWords.lastPlayerLine(last("paused", 5 * MIN), PHONE, NOW))
        assertEquals("Mac lost connection · 1 hour ago", QueueWords.lastPlayerLine(last("dropped", HOUR), PHONE, NOW))
        assertEquals("under a minute: no time", "Paused on Mac", QueueWords.lastPlayerLine(last("paused", 20_000), PHONE, NOW))
        assertEquals("Paused on another device · 2 minutes ago", QueueWords.lastPlayerLine(last("paused", 2 * MIN, name = ""), PHONE, NOW))
        assertEquals("an unknown state reads as paused (§2.6)", "Paused on Mac · 5 minutes ago", QueueWords.lastPlayerLine(last("stopped", 5 * MIN), PHONE, NOW))
    }

    @Test fun v028_noLineForThisPhoneNoneOrAnUnknownState() {
        assertNull(QueueWords.lastPlayerLine(last("paused", MIN, id = PHONE), PHONE, NOW))
        assertNull(QueueWords.lastPlayerLine(null, PHONE, NOW))
        assertNull("no state: not known", QueueWords.lastPlayerLine(last(null, 0), PHONE, NOW))
    }

    @Test fun v028_theLiveQueuesRowSaysWhereItPausedOrDropped() {
        val snapshot = QueueList.Snapshot(listOf(queue("copper", 31, mac(), 10 * MIN), queue("velvet", 48, mac(), 2 * HOUR)),
            serverTimeMs = NOW)
        fun rows(lp: io.github.segno_app.core.connect.LastPlayer?, online: Boolean = true) =
            QueueWords.rows(snapshot, PHONE, "copper", playingHere = false, online = online, nowMs = NOW, lastPlayer = lp)
        assertEquals("31 songs · Paused on Mac · 5 minutes ago", rows(last("paused", 5 * MIN))[0].detail)
        assertEquals("31 songs · Mac lost connection · 2 minutes ago", rows(last("dropped", 2 * MIN))[0].detail)
        assertEquals("only the live queue's row", "48 songs · Mac · 2 hours ago", rows(last("paused", 5 * MIN))[1].detail)
        assertEquals("without lastPlayer as before", "31 songs · Mac · 10 minutes ago", rows(null)[0].detail)
        assertEquals("offline (S5) as before", "31 songs · Mac · 10 minutes ago", rows(last("paused", 5 * MIN), online = false)[0].detail)
    }

    @Test fun aMacPausedInsideItsLeaseIsPausedNotPlaying() {
        val snapshot = QueueList.Snapshot(listOf(queue("copper", 31, mac(), MIN, lease = leaseOf(mac()))), serverTimeMs = NOW)
        fun row(lp: io.github.segno_app.core.connect.LastPlayer?) =
            QueueWords.rows(snapshot, PHONE, "copper", playingHere = false, online = true, nowMs = NOW, lastPlayer = lp)[0].detail
        assertEquals("31 songs · Paused on Mac", row(last("paused", 20_000)))
        assertEquals("Playing on Mac · 31 songs", row(last("playing", MIN)))
    }
}
