package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.Lease
import io.github.segno_app.core.queues.QueueWithSongs
import io.github.segno_app.core.queues.SegnoQueue
import io.github.segno_app.core.segno.SegnoClient
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** Segno Connect §2.4 holder rules and §2.8/§2.9 commands, against a fake player and transport. */
@OptIn(ExperimentalCoroutinesApi::class)
class HolderTest {
    private class FakePlayer : HolderPlayer {
        override val state = MutableStateFlow(HolderPlayerState())
        var installed: QueueWithSongs? = null
        var adopted = 0
        var stoppedCalls = 0
        /** Audio focus refused: an install asked to play stays paused. */
        var focusDenied = false
        /** The engine's position now (it moves without a state change while a song plays). */
        var livePosition: Long? = null
        override fun positionMs() = livePosition ?: state.value.positionMs
        /** The list in the player (install, adopt): a jump plays the song it has there. */
        var items: List<String>? = null
        override fun install(queue: QueueWithSongs, index: Int, positionMs: Long, play: Boolean): Boolean {
            installed = queue; items = queue.queue.items
            // A real engine passes through not-playing states while loading: never a pause (lesson 11).
            state.value = state.value.copy(playing = false)
            state.value = HolderPlayerState(index, queue.queue.items?.getOrNull(index), play && !focusDenied, positionMs, state.value.pauses, state.value.seeks)
            return true
        }
        /** As the engine: nothing to play in an empty list (EngineHolderPlayer.adopt). */
        override fun adopt(queue: QueueWithSongs): Boolean { adopted++; items = queue.queue.items; return !queue.queue.items.isNullOrEmpty() }
        override fun play() { state.value = state.value.copy(playing = true) }
        override fun pause() { state.value = state.value.copy(playing = false, pauses = state.value.pauses + 1) }
        override fun stop() { stoppedCalls++; state.value = HolderPlayerState() }
        override fun seek(positionMs: Long) { state.value = state.value.copy(positionMs = positionMs, seeks = state.value.seeks + 1) }
        override fun jump(index: Int, positionMs: Long) { state.value = state.value.copy(index = index, songId = items?.getOrNull(index) ?: "so_$index", positionMs = positionMs) }
        override fun next(): Boolean { jump((state.value.index ?: 0) + 1, 0); return true }
        /** False: the start never produced audio (a background start Android refused). */
        var audio = true
        var audioDelayMs = 0L
        override suspend fun awaitAudio(timeoutMs: Long): Boolean { kotlinx.coroutines.delay(audioDelayMs); return audio }
    }

    private class Write(val body: JsonObject, val leaseId: String, val version: Long?, val commandId: String?, val error: String?) {
        val kind get() = (body["kind"] as JsonPrimitive).content
        fun has(key: String) = body.containsKey(key)
    }

    private class FakeTransport : HolderTransport {
        val writes = mutableListOf<Write>()
        var answer: (Write) -> SegnoClient.ConnectAnswer = { SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}}""", null) }
        var reads = 0
        /** Each write takes this long to answer (writes in flight at the same time). */
        var answerDelayMs = 0L
        /** Throws instead of answering for the next n writes (no network). */
        var failNext = 0
        /** The queue's `state` in reads (a conflict's adopted queue). */
        var queueState: String = "paused"
        /** The `lease` in reads: by default this phone's own (Segno shows `leaseId` only to its holder, §7.1). */
        var queueLease: Lease? = Lease(leaseId = "ls_1", deviceId = "d_phone")
        override suspend fun playback(queueId: String, body: JsonObject, leaseId: String, version: Long?, commandId: String?, error: String?): SegnoClient.ConnectAnswer {
            val w = Write(body, leaseId, version, commandId, error); writes += w
            kotlinx.coroutines.delay(answerDelayMs)
            if (failNext > 0) { failNext--; throw java.io.IOException("offline") }
            return answer(w)
        }
        /** How long the read of each queue takes (two starts in flight at once). */
        var queueDelayMs: (String) -> Long = { 0 }
        /** The items in reads (empty: the last song removed). */
        var queueItems = listOf("so_0", "so_1", "so_2")
        override suspend fun queue(id: String): QueueWithSongs? { reads++
            kotlinx.coroutines.delay(queueDelayMs(id))
            return QueueWithSongs(SegnoQueue(id, items = queueItems, albumIds = queueItems.map { "al" }, version = 5L + reads, positionMsAt = 1000, state = queueState, lease = queueLease), emptyMap()) }
    }

    private val lease = Lease(leaseId = "ls_1", deviceId = "d_phone", renewMs = 30_000)

    private fun TestScope.session(player: FakePlayer, t: HolderTransport, ended: MutableList<String> = mutableListOf()) =
        HolderSession(backgroundScope, player, t, onEnded = { ended += it }, nowMs = { currentTime }).also { runCurrent() }

    @Test fun startPlaysWithTheGrantedLeaseAndConfirmsTheCommand() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        assertTrue(s.start("q_1", lease, index = 1, positionMs = 2_000, commandId = "c_1"))
        runCurrent()
        assertEquals("q_1", p.installed?.queue?.id)
        val first = t.writes.single()
        assertEquals("state", first.kind); assertEquals("ls_1", first.leaseId); assertEquals(6L, first.version)
        assertEquals("c_1", first.commandId)
        assertFalse("the loading engine's not-playing state is no pause", t.writes.any { (it.body["state"] as? JsonPrimitive)?.content == "paused" })
    }

    @Test fun heartbeatsCarryThePositionNowNotTheLastStateChange() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        p.livePosition = 30_000
        advanceTimeBy(30_001); runCurrent()
        assertEquals("Segno counts plays from these positions (§2.13)", JsonPrimitive(30_000L), t.writes.last().body["positionMs"])
    }

    @Test fun heartbeatEveryRenewWhilePlayingNoneWhilePausedNoRelease() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        advanceTimeBy(30_001); runCurrent()
        assertEquals("heartbeat", t.writes.last().kind)
        advanceTimeBy(30_000); runCurrent()
        assertEquals(2, t.writes.count { it.kind == "heartbeat" })
        p.pause(); runCurrent()
        val paused = t.writes.last()
        assertEquals("paused", (paused.body["state"] as JsonPrimitive).content)
        assertFalse("a pause never releases", paused.has("release"))
        val count = t.writes.size
        advanceTimeBy(120_000); runCurrent()
        assertEquals("no heartbeats while paused", count, t.writes.size)
        assertTrue("the paused queue stays in the player", s.holding)
        assertFalse("the paused write ended the lease (BP-LEASE-03)", s.hasLease)
    }

    @Test fun trackSeekAndEndOfQueue() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        p.next(); runCurrent()
        assertEquals("track", t.writes.last().kind)
        p.seek(9_000); runCurrent()
        assertEquals("seek", t.writes.last().kind)
        p.state.value = p.state.value.copy(playing = false, finished = true); runCurrent()
        val last = t.writes.last()
        assertEquals(JsonPrimitive(true), last.body["release"]); assertEquals(JsonPrimitive(true), last.body["finished"])
        assertFalse(s.holding); assertEquals(listOf("finished"), ended)
    }

    @Test fun versionConflictAdoptsLeaseLostStops() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        t.queueState = "playing"
        t.answer = { SegnoClient.ConnectAnswer(409, """{"code": "version_conflict", "currentKind": "queue", "current": {"id": "q_1", "version": 40}}""", null) }
        val before = t.writes.size
        p.seek(1_000); runCurrent()
        // Each conflict adopts Segno's queue; the write goes once more on its version, then no more.
        assertEquals("each conflict's queue is taken", 2, p.adopted)
        assertEquals("the seek is sent once more, not again", listOf("seek", "seek"), t.writes.drop(before).map { it.kind })
        t.answer = { SegnoClient.ConnectAnswer(409, """{"code": "lease_lost"}""", null) }
        p.seek(2_000); runCurrent()
        assertFalse(s.holding); assertEquals(1, p.stoppedCalls); assertEquals(listOf("lease_lost"), ended)
    }

    @Test fun noAnswerMarksWritesFailingAndKeepsTheCommand() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answer = { throw java.io.IOException() }
        s.local("c_9") { p.seek(5_000) }; runCurrent()
        assertTrue(s.writesFailing)
        t.answer = { SegnoClient.ConnectAnswer(200, "{}", null) }
        p.seek(6_000); runCurrent()
        assertFalse(s.writesFailing)
        assertEquals("the unconfirmed command rides on the next write", "c_9", t.writes.last().commandId)
    }

    @Test fun executorSkipsExpiredStopsAndFollowsLoad() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        val x = HolderExecutor(s, p)
        x.handle(QueueCommand("c_0", "q_1", "load", 3, index = 2, lease = lease, expiresAtMs = 1_000), serverTimeMs = 2_000)
        assertNull("an expired command is a replay", p.installed)
        x.handle(QueueCommand("c_1", "q_1", "load", 3, index = 2, lease = lease), serverTimeMs = null); runCurrent()
        assertEquals(2, p.state.value.index); assertTrue(p.state.value.playing)
        assertEquals("c_1", t.writes.last().commandId)
        x.handle(QueueCommand("c_2", "q_1", "load", 9, index = 0), null); runCurrent()
        assertEquals("a load of the held queue without a lease keeps the lease", "ls_1", t.writes.last().leaseId)
        x.handle(QueueCommand("c_3", "q_1", "stop", null, reason = "transferred"), null); runCurrent()
        assertFalse(s.holding); assertEquals(listOf("transferred"), ended)
    }

    @Test fun previousRuleAndRoutedPause() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        val x = HolderExecutor(s, p)
        s.start("q_1", lease, index = 2, positionMs = 10_000); runCurrent()
        x.handle(QueueCommand("c_p", "q_1", "previous", null), null); runCurrent()
        assertEquals("more than 3 s in: restart", 2, p.state.value.index); assertEquals(0L, p.state.value.positionMs)
        x.handle(QueueCommand("c_q", "q_1", "previous", null), null); runCurrent()
        assertEquals("at the start: the previous item", 1, p.state.value.index)
        x.handle(QueueCommand("c_r", "q_1", "pause", null), null); runCurrent()
        val w = t.writes.last()
        assertEquals("c_r", w.commandId); assertFalse(w.has("release"))
        assertTrue("paused, the queue stays here without a lease (BP-LEASE-03)", s.holding)
        assertFalse(s.hasLease); assertTrue(s.pausedHere.value)
    }

    /** A routed start that never produces audio answers `cannot_play` (Segno keeps the old holder) and stops here. */
    @Test fun aRoutedStartWithoutAudioAnswersCannotPlay() = runTest {
        val p = FakePlayer().apply { audio = false }; val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        assertFalse(s.start("q_1", lease, index = 0, positionMs = 0, commandId = "c_take"))
        runCurrent()
        val w = t.writes.single()
        assertEquals("heartbeat", w.kind); assertEquals("c_take", w.commandId); assertEquals("cannot_play", w.error)
        assertFalse("no playing write confirms it", t.writes.any { (it.body["state"] as? JsonPrimitive)?.content == "playing" })
        assertEquals(1, p.stoppedCalls)
        assertFalse(s.holding)
        assertEquals(listOf("cannot_play"), ended)
    }

    // ---- holder edge cases ----

    @Test fun stateWritesNeverNameTheCurrentItem() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease, index = 1); runCurrent()
        p.pause(); runCurrent()
        val states = t.writes.filter { it.kind == "state" }
        assertEquals(2, states.size)
        assertTrue("M1: Segno refuses a state write whose index differs", states.none { it.has("currentIndex") || it.has("songId") })
    }

    @Test fun writesInFlightTogetherGoOneAtATimeWithFreshVersions() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 100
        p.seek(5_000); p.pause(); runCurrent()
        advanceTimeBy(1_000); runCurrent()
        val versions = t.writes.map { it.version }
        assertEquals("H4: no two writes share an If-Match", versions.size, versions.toSet().size)
    }

    @Test fun aLostWriteMakesTheNextOneATrackWrite() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 1
        p.next(); runCurrent()
        assertEquals("track", t.writes.last().kind)
        p.pause(); runCurrent()
        val after = t.writes.last()
        assertEquals("H4: Segno gets the song and the state again", "track", after.kind)
        assertEquals(JsonPrimitive(1), after.body["currentIndex"]); assertEquals(JsonPrimitive("paused"), after.body["state"])
        assertEquals("the lost change's cause goes again (§7.6)", JsonPrimitive(TrackCause.AUTO), after.body["cause"])
    }

    @Test fun aConflictedPauseIsSentAgainAfterAdopting() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.reads = 10 // Segno wrote meanwhile: the re-read is newer
        var conflicts = 1
        t.answer = { if (conflicts-- > 0) SegnoClient.ConnectAnswer(409, """{"code":"version_conflict"}""", null)
            else SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}}""", null) }
        p.pause(); runCurrent()
        val pauses = t.writes.filter { (it.body["state"] as? JsonPrimitive)?.content == "paused" }
        assertEquals("H4: the pause is not dropped", 2, pauses.size)
        assertNotEquals(pauses[0].version, pauses[1].version)
    }

    @Test fun theFinishedReleaseIsSentAgainAfterAConflict() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        var conflicts = 1
        t.answer = { if (conflicts-- > 0) SegnoClient.ConnectAnswer(409, """{"code":"version_conflict"}""", null)
            else SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}}""", null) }
        s.release(finished = true); runCurrent()
        val releases = t.writes.filter { it.body["finished"] == JsonPrimitive(true) }
        assertEquals("L3: the queue finishes (and the end-of-queue station can start)", 2, releases.size)
        assertEquals(listOf("finished"), ended)
    }

    private fun macHolds(version: Long = 6) = LiveInput.Updated(LiveSnapshot("q_1", SegnoQueue("q_1", items = listOf("so_0", "so_1", "so_2"),
        version = version, state = "playing", lease = Lease(leaseId = "ls_mac", deviceId = "d_mac"))), 0)

    @Test fun aReplayedStopFromBeforeANewStartIsSkipped() = runTest {
        // The stop was meant for an older lease (Segno replays device events for 10 min on `since`).
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        val stop = QueueCommand("c_stop", "q_1", QueueCommand.STOP, version = null, reason = "transferred", expiresAtMs = 1_000)
        HolderExecutor(s, p).handle(stop, serverTimeMs = 60_000)
        assertTrue("§7.9.8: an expired command is ignored, stop included", s.holding)
    }

    @Test fun anOldLiveViewRightAfterTheSocketReopensDoesNotStopAFreshStart() = runTest {
        // The last view before the socket closed showed the Mac; the phone starts anew (car Play), the
        // socket opens, and the old view is emitted again (catching up) before GET /live answers.
        val store = LiveStore()
        store.apply(LiveInput.Opened); store.apply(macHolds()); store.apply(LiveInput.Dropped)
        val p = FakePlayer(); val s = session(p, FakeTransport())
        s.start("q_1", lease); runCurrent()
        store.apply(LiveInput.Opened)
        s.reconcile(store.state.value, "d_phone")
        assertTrue("a view from before this start must not stop it", s.holding)
    }

    @Test fun aStopMissedWhileTheSocketWasClosedEndsThePausedHolderOnTheFreshView() = runTest {
        // H1 without the expired-stop carve-out: the replayed stop is skipped, the fresh GET /live after reopening says
        // the Mac holds now, and reconcile ends the paused holder.
        val store = LiveStore()
        val p = FakePlayer(); val s = session(p, FakeTransport())
        s.start("q_1", lease); runCurrent()
        p.pause(); runCurrent()
        store.apply(LiveInput.Opened)
        HolderExecutor(s, p).handle(QueueCommand("c_stop", "q_1", QueueCommand.STOP, version = null, reason = "resumed_elsewhere", expiresAtMs = 1_000), serverTimeMs = 60_000)
        s.reconcile(store.state.value, "d_phone")
        assertTrue("catching up: nothing decided yet", s.holding)
        store.apply(macHolds(9))
        s.reconcile(store.state.value, "d_phone")
        assertFalse("H1: the fresh view names another holder", s.holding)
    }

    @Test fun withoutAnAnswerFromSegnoThePhonePlaysLocally() {
        // No answer at all, or a proxy's 502/503/504 in front of a stopped Segno (no answer either). Holder or not, the
        // decision does not depend on the lease.
        for (status in listOf(0, 502, 503, 504)) assertTrue("$status", playsLocallyWithoutAnswer(Outcome.Failed("c_1", status, null)))
        assertFalse("Segno answered (refused): no fallback", playsLocallyWithoutAnswer(Outcome.Failed("c_1", 409, "live_held")))
        assertFalse("a server error from Segno itself", playsLocallyWithoutAnswer(Outcome.Failed("c_1", 500, null)))
        assertFalse(playsLocallyWithoutAnswer(Outcome.Failed("c_1", 404, null)))
    }

    @Test fun ownMusicStartedWithoutSegnoStaysOwnWhilePausedUntilHandedOver() {
        // Reachability stays ONLINE; the paused fallback album must not give way to the old live queue.
        val own = OwnMusic()
        assertFalse("nothing started: Connect owns the queue", own.own(playing = false, holding = false))
        assertTrue("playing without a lease is own music already", own.own(playing = true, holding = false))
        own.started()
        assertTrue("paused: still the phone's own", own.own(playing = false, holding = false))
        assertFalse("holding: Connect", own.own(playing = false, holding = true))
        // Segno back (a fresh GET /live) while it plays: hand it over; the flag stays until that worked.
        assertTrue(own.segnoBack(playing = true, holding = false))
        assertTrue(own.own(playing = false, holding = false))
        own.handedOver()
        assertFalse(own.own(playing = false, holding = false))
        // Segno back while paused: it gives way, the live queue shows.
        own.started()
        assertFalse(own.segnoBack(playing = false, holding = false))
        assertFalse(own.own(playing = false, holding = false))
    }

    @Test fun aHolderStopsWhenTheLiveViewShowsAnotherHolderAndThePausedQueueWhenAnotherIsLive() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        s.reconcile("q_1", "d_phone", "d_phone")
        assertTrue(s.holding)
        s.reconcile("q_1", "d_mac", "d_phone")
        assertFalse("H1: another device holds the queue", s.holding)
        val p2 = FakePlayer()
        val s2 = session(p2, FakeTransport())
        s2.start("q_1", lease); runCurrent()
        p2.pause(); runCurrent()
        s2.reconcile("q_1", null, "d_phone")
        assertTrue("§7.9.4: paused here nobody holds a lease; the queue waits here", s2.holding)
        s2.reconcile("q_2", null, "d_phone")
        assertFalse("another queue is live", s2.holding)
    }

    @Test fun aPendingRoutedStartIsNotStoppedByTheOldHolderInTheLiveView() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        p.audioDelayMs = 1_000
        backgroundScope.launch { s.start("q_1", lease, commandId = "c_1") }; runCurrent()
        s.reconcile("q_1", "d_mac", "d_phone")
        assertTrue("the old holder still shows until Segno has the confirmation", s.holding)
    }

    @Test fun anOlderStartEndingDoesNotEndANewerOne() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        p.audio = false; p.audioDelayMs = 1_000
        backgroundScope.launch { s.start("q_a", lease, commandId = "c_a") }; runCurrent()
        assertTrue(s.start("q_b", lease.copy(leaseId = "ls_2")))
        advanceTimeBy(2_000); runCurrent()
        assertEquals("M6: the newer session stays", "q_b", s.queueId)
        assertTrue(ended.isEmpty())
    }

    @Test fun itemsForAListAlreadyHeldDoNotRestartAnything() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        val v = s.version!!
        t.answer = { SegnoClient.ConnectAnswer(200, """{"version": $v}""", null) }
        // the read gives the same list again in a version not newer than the held one
        val sameRead = object : HolderTransport by t {
            override suspend fun queue(id: String) = QueueWithSongs(SegnoQueue(id, items = listOf("so_0", "so_1", "so_2"), version = v), emptyMap())
        }
        val s2 = HolderSession(backgroundScope, p, sameRead).also { runCurrent() }
        s2.start("q_1", lease); runCurrent()
        val adopted = p.adopted
        s2.adoptItems(v); runCurrent()
        assertEquals("H5: items after the answer already gave the list: no second apply", adopted, p.adopted)
    }

    /**
     * ListFollower: a newer list whose read finds no answer (no session or no network) is read once,
     * not again and again on the main thread; a later announced version reads again; an ended session follows nothing.
     */
    @Test fun aNewerListWhoseReadFailsIsNotReadAgainUntilALaterVersion() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        var answer: QueueWithSongs? = null
        var reads = 0
        var online = true
        val transport = object : HolderTransport by t {
            override suspend fun queue(id: String): QueueWithSongs? {
                if (online) return t.queue(id)
                reads++; check(reads < 10) { "the follower spins" }
                return answer
            }
        }
        val s = HolderSession(backgroundScope, p, transport).also { runCurrent() }
        s.start("q_1", lease); runCurrent()
        val held = s.version!!
        online = false
        val announced = SegnoQueue("q_1", items = listOf("so_0", "so_2"), version = held + 1)
        var latest: SegnoQueue? = announced
        val lists = ListFollower(backgroundScope, s) { latest }
        lists.follow(announced); runCurrent()
        assertEquals("one read, no retry of the same version", 1, reads)
        lists.follow(announced); runCurrent()
        assertEquals(1, reads)

        val later = announced.copy(version = held + 2)
        answer = QueueWithSongs(later.copy(albumIds = listOf("al", "al"), state = "paused", lease = t.queueLease), emptyMap())
        latest = later
        val adopted = p.adopted
        lists.follow(later); runCurrent()
        assertEquals("a later version reads again", 2, reads)
        assertEquals(adopted + 1, p.adopted)
        assertTrue(s.version!! >= held + 2)

        s.stopped("ended"); runCurrent()
        lists.follow(later.copy(version = held + 9)); runCurrent()
        assertEquals("an ended session follows nothing", 2, reads)
    }

    /** ListFollower: a reconnect reads a list again whose read had failed (as the Mac). */
    @Test fun aReconnectReadsAgainAListWhoseReadFailed() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        var answer: QueueWithSongs? = null
        var reads = 0
        var online = true
        val transport = object : HolderTransport by t {
            override suspend fun queue(id: String): QueueWithSongs? = if (online) t.queue(id) else { reads++; answer }
        }
        val s = HolderSession(backgroundScope, p, transport).also { runCurrent() }
        s.start("q_1", lease); runCurrent()
        val held = s.version!!
        online = false
        val announced = SegnoQueue("q_1", items = listOf("so_0", "so_2"), version = held + 1)
        val lists = ListFollower(backgroundScope, s) { announced }
        lists.follow(announced); runCurrent()
        lists.follow(announced); runCurrent()
        assertEquals(1, reads)
        answer = QueueWithSongs(announced.copy(albumIds = listOf("al", "al"), state = "paused", lease = t.queueLease), emptyMap())
        val adopted = p.adopted
        lists.connectionBack(); runCurrent()
        assertEquals("read again after the reconnect", 2, reads)
        assertEquals(adopted + 1, p.adopted)
    }

    /** ListFollower: one read at a time; a version announced during a read is read once after it. */
    @Test fun aVersionAnnouncedDuringAReadIsReadOnceAfterIt() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val reads = mutableListOf<Long>()
        var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var latest: SegnoQueue? = null
        val transport = object : HolderTransport by t {
            override suspend fun queue(id: String): QueueWithSongs? {
                val q = latest ?: return t.queue(id)
                reads += q.version
                gate?.await()
                return QueueWithSongs(q.copy(albumIds = q.items!!.map { "al" }, state = "paused", lease = t.queueLease), emptyMap())
            }
        }
        val s = HolderSession(backgroundScope, p, transport).also { runCurrent() }
        s.start("q_1", lease); runCurrent()
        val held = s.version!!
        val first = SegnoQueue("q_1", items = listOf("so_0", "so_2"), version = held + 1)
        val second = SegnoQueue("q_1", items = listOf("so_0"), version = held + 5)
        val lists = ListFollower(backgroundScope, s) { latest }
        gate = kotlinx.coroutines.CompletableDeferred()
        latest = first
        lists.follow(first); runCurrent()
        assertEquals(listOf(held + 1), reads)
        latest = second
        lists.follow(second); runCurrent()
        assertEquals("no second read while one is in flight", listOf(held + 1), reads)
        gate!!.complete(Unit); runCurrent()
        assertEquals("the newer version is read once after it", listOf(held + 1, held + 5), reads)
    }

    // ---- lease re-grants, Play here inside the queue, newer lists ----

    @Test fun aReGrantedLeaseInAWriteAnswerIsAdopted() = runTest {
        // H2: Segno re-grants an expired lease to its own device's write; the new token is used from then on.
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answer = { SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}, "lease": {"leaseId": "ls_regrant", "deviceId": "d_phone"}}""", null) }
        p.seek(1_000); runCurrent()
        assertEquals("the write that got the re-grant still went with the old token", "ls_1", t.writes.last().leaseId)
        t.answer = { SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}}""", null) }
        p.seek(2_000); runCurrent()
        assertEquals("H2: the next write carries the re-granted lease", "ls_regrant", t.writes.last().leaseId)
        advanceTimeBy(30_001); runCurrent()
        assertEquals("heartbeat", t.writes.last().kind)
        assertEquals("and so do the heartbeats", "ls_regrant", t.writes.last().leaseId)
        assertTrue(s.holding)
    }

    @Test fun aPlayHereElsewhereInTheQueueRestartsFromSegnosPlace() = runTest {
        // L4: the core half of ConnectPlayback.outcome's restart path (stopped, then start with the answer's queue):
        // the holder ends the old session and plays from Segno's current item and position, with the new lease.
        val p = FakePlayer(); val ended = mutableListOf<String>(); val inner = FakeTransport()
        val t = object : HolderTransport by inner {
            override suspend fun queue(id: String) = QueueWithSongs(SegnoQueue(id, items = listOf("so_0", "so_1", "so_2"), currentIndex = 2,
                version = 20, positionMsAt = 4_000, state = "paused"), emptyMap())
        }
        val s = HolderSession(backgroundScope, p, t, onEnded = { ended += it }).also { runCurrent() }
        s.start("q_1", lease, index = 0, positionMs = 0); runCurrent()
        assertEquals(0, p.state.value.index)
        val answer = SegnoQueue("q_1", items = listOf("so_0", "so_1", "so_2"), currentIndex = 2, version = 20, positionMsAt = 4_500)
        s.stopped("play_here elsewhere in the queue")
        assertTrue(s.start("q_1", lease.copy(leaseId = "ls_2"), known = answer)); runCurrent()
        assertEquals("L4: Segno's current item", 2, p.state.value.index)
        assertEquals("the answer's position (newer than the read's)", 4_500L, p.state.value.positionMs)
        assertTrue(p.state.value.playing)
        assertEquals("ls_2", inner.writes.last().leaseId)
        assertEquals(listOf("play_here elsewhere in the queue"), ended)
        assertTrue(s.holding); assertEquals("the read's v20, then its write's answer", 21L, s.version)
    }

    @Test fun aNewerListIsAdoptedAndTheCurrentSongPlaysOn() = runTest {
        // H5: the core half of ListFollower: a newer version with other items (an own edit, Skip album,
        // Dislike) is read and adopted in place; the current song plays on. `items` is a notice: nothing is written (§7.9.9).
        val p = FakePlayer(); val inner = FakeTransport()
        var version = 10L
        var items = listOf("so_0", "so_1", "so_2")
        val t = object : HolderTransport by inner {
            override suspend fun queue(id: String) = QueueWithSongs(SegnoQueue(id, items = items, currentIndex = 0,
                version = version, state = "playing"), emptyMap())
        }
        val s = HolderSession(backgroundScope, p, t).also { runCurrent() }
        s.start("q_1", lease); runCurrent()
        val installed = p.installed; val adopted = p.adopted; val writes = inner.writes.size
        version = 11; items = listOf("so_0", "so_9")
        s.adoptItems(null); runCurrent()
        assertEquals("H5: the newer list is adopted", adopted + 1, p.adopted)
        assertSame("not installed again (no restart)", installed, p.installed)
        assertEquals("v11 read", 11L, s.version); assertEquals(listOf("so_0", "so_9"), s.items)
        assertTrue(p.state.value.playing)
        assertTrue("Segno's current song is the playing one: no write", inner.writes.drop(writes).isEmpty())
    }

    // ---- starts and stops racing their queue reads; commands without an answer ----

    @Test fun anOlderStartWhoseReadComesBackLaterGivesWayToTheNewerOne() = runTest {
        // Album A then album B tapped quickly: B's queue read answers first; A's must not overwrite B (and stop on lease_lost).
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        t.queueDelayMs = { if (it == "q_a") 500 else 100 }
        val s = session(p, t, ended)
        var a: Boolean? = null
        backgroundScope.launch { a = s.start("q_a", lease) }
        backgroundScope.launch { s.start("q_b", lease.copy(leaseId = "ls_b")) }
        advanceTimeBy(1_000); runCurrent()
        assertEquals(false, a)
        assertEquals("q_b", s.queueId); assertEquals("q_b", p.installed?.queue?.id)
        assertTrue("every write goes with B's lease", t.writes.all { it.leaseId == "ls_b" })
        assertTrue(ended.isEmpty())
    }

    @Test fun aStopWhileAStartReadsTheQueueEndsThatStart() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        t.queueDelayMs = { 500 }
        val s = session(p, t)
        var started: Boolean? = null
        backgroundScope.launch { started = s.start("q_1", lease) }; runCurrent()
        s.stopped("transferred", "q_1")
        advanceTimeBy(1_000); runCurrent()
        assertEquals(false, started); assertFalse(s.holding); assertNull(p.installed)
    }

    @Test fun aStopNamingAnotherQueueDoesNotStopTheHeldOne() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_b", lease); runCurrent()
        HolderExecutor(s, p).handle(QueueCommand("c_stop", "q_a", QueueCommand.STOP, version = null, reason = "resumed_elsewhere"), null)
        assertTrue("a stop for the old queue A is not for B", s.holding)
        HolderExecutor(s, p).handle(QueueCommand("c_stop2", "q_b", QueueCommand.STOP, version = null, reason = "transferred"), null)
        assertFalse(s.holding); assertEquals(listOf("transferred"), ended)
    }

    @Test fun aRoutedPreviousTwoMinutesIntoASongRestartsIt() = runTest {
        // The state's position is the one of the track start; the engine has moved on since.
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease, index = 2, positionMs = 0); runCurrent()
        p.livePosition = 120_000
        HolderExecutor(s, p).handle(QueueCommand("c_p", "q_1", "previous", null), null); runCurrent()
        assertEquals("§7.9.5: restart, not the previous item", 2, p.state.value.index)
    }

    @Test fun theFinishedReleaseArmsTheEndGraceBeforeItsWriteAnswers() = runTest {
        // Segno's live.updated (lease null) can arrive before the release's 200: reconcile ends the session "no lease".
        val p = FakePlayer(); val t = FakeTransport(); var finishing = 0
        val s = HolderSession(backgroundScope, p, t, onFinishing = { finishing++ }).also { runCurrent() }
        s.start("q_1", lease); runCurrent()
        s.reconcile("q_1", "d_phone", "d_phone") // Segno confirmed this lease
        t.answerDelayMs = 500
        p.state.value = p.state.value.copy(playing = false, finished = true); runCurrent()
        s.reconcile("q_1", null, "d_phone"); runCurrent()
        advanceTimeBy(1_000); runCurrent()
        assertEquals("the foreground grace is armed whichever ends the session", 1, finishing)
    }

    @Test fun aGatewayErrorIsNoAnswerAndTheCommandRidesOnTheNextTrackWrite() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answer = { SegnoClient.ConnectAnswer(503, "", null) }
        s.local("c_9") { p.seek(5_000) }; runCurrent()
        assertTrue(s.writesFailing)
        t.answer = { SegnoClient.ConnectAnswer(200, "{}", null) }
        p.pause(); runCurrent()
        assertEquals("track", t.writes.last().kind); assertEquals("c_9", t.writes.last().commandId)
    }

    @Test fun aConflictWhoseReReadFailsKeepsTheCommandForTheNextWrite() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val failingRead = object : HolderTransport by t {
            var fail = false
            override suspend fun queue(id: String) = if (fail) null else t.queue(id)
        }
        val s2 = HolderSession(backgroundScope, p, failingRead).also { runCurrent() }
        s2.start("q_1", lease); runCurrent()
        failingRead.fail = true
        var conflicts = 1
        t.answer = { if (conflicts-- > 0) SegnoClient.ConnectAnswer(409, """{"code":"version_conflict"}""", null)
            else SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}}""", null) }
        s2.local("c_9") { p.seek(5_000) }; runCurrent()
        failingRead.fail = false
        p.pause(); runCurrent()
        assertEquals("track", t.writes.last().kind); assertEquals("c_9", t.writes.last().commandId)
    }

    @Test fun aCommandOnAConflictedHeartbeatIsSentAgain() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.queueState = "playing"
        var conflicts = 1
        t.answer = { if (conflicts-- > 0) SegnoClient.ConnectAnswer(409, """{"code":"version_conflict"}""", null)
            else SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}}""", null) }
        s.local("c_n") { }; advanceTimeBy(1_000); runCurrent() // nothing changes: confirmed on a heartbeat
        assertEquals(listOf("c_n", "c_n"), t.writes.filter { it.kind == "heartbeat" }.map { it.commandId })
    }

    @Test fun aHolderWriteAnswered401EndsTheSession() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); var unauthorized = 0
        val s = HolderSession(backgroundScope, p, t, onUnauthorized = { unauthorized++ }).also { runCurrent() }
        s.start("q_1", lease); runCurrent()
        t.answer = { SegnoClient.ConnectAnswer(401, "", null) }
        p.seek(1_000); runCurrent()
        assertEquals(1, unauthorized)
    }

    @Test fun changesWhileARoutedStartWaitsForAudioAreNotWrittenBeforeIt() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        p.audioDelayMs = 1_000
        val s = session(p, t)
        backgroundScope.launch { s.start("q_1", lease, index = 0, positionMs = 0, commandId = "c_take") }; runCurrent()
        p.next(); runCurrent() // a broken first song skipped while it waited
        assertTrue("nothing confirms the takeover before audio plays", t.writes.isEmpty())
        advanceTimeBy(1_500); runCurrent()
        val w = t.writes.single()
        assertEquals("track", w.kind); assertEquals(JsonPrimitive(1), w.body["currentIndex"]); assertEquals("c_take", w.commandId)
    }

    @Test fun aStartThatDoesNotPlayIsWrittenPaused() = runTest {
        val p = FakePlayer().apply { focusDenied = true }; val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        assertEquals(JsonPrimitive("paused"), t.writes.single().body["state"])
    }

    @Test fun aHoldersLocalJumpIsATrackWriteThatPlayWaitsFor() = runTest {
        // A queue row tapped as the holder jumps here; Play waits until Segno has it.
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 500
        s.byHand(TrackCause.JUMP) { p.jump(2, 0); true }; runCurrent()
        var settled = false
        backgroundScope.launch { s.awaitWrites(5_000); settled = true }; runCurrent()
        assertFalse("the track write is still in flight", settled)
        advanceTimeBy(600); runCurrent()
        assertTrue(settled)
        assertEquals("track", t.writes.last().kind); assertEquals(JsonPrimitive(2), t.writes.last().body["currentIndex"])
        assertEquals(JsonPrimitive(TrackCause.JUMP), t.writes.last().body["cause"])
    }

    // ---- Segno 0.28.0 (§7.9.8 stop leaseId, BP-CONN-18) ----

    @Test fun v028_aStopNamingAnotherLeaseIsIgnoredAndOneNamingOursStops() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        val x = HolderExecutor(s, p)
        x.handle(QueueCommand("c_s1", "q_1", QueueCommand.STOP, version = null, reason = "transferred", leaseId = "ls_old"), null)
        assertTrue("a late stop for an older lease of the same queue is not for this one", s.holding)
        assertEquals(0, p.stoppedCalls)
        x.handle(QueueCommand("c_s2", "q_1", QueueCommand.STOP, version = null, reason = "new_queue", leaseId = "ls_1"), null)
        assertFalse(s.holding); assertEquals(listOf("new_queue"), ended)
    }

    @Test fun v028_aStopWithoutALeaseIdStopsAsBefore() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        HolderExecutor(s, p).handle(QueueCommand("c_s", "q_1", QueueCommand.STOP, version = null, reason = "queue_deleted"), null)
        assertFalse(s.holding); assertEquals(listOf("queue_deleted"), ended)
    }

    @Test fun v028_aStopForTheOldLeaseDoesNotEndAStartWithANewOne() = runTest {
        // play_here with ls_2 while the queue read is in flight; Segno's stop of the old lease ls_1 arrives late.
        val p = FakePlayer(); val t = FakeTransport()
        t.queueDelayMs = { 500 }
        val s = session(p, t)
        var started: Boolean? = null
        backgroundScope.launch { started = s.start("q_1", lease.copy(leaseId = "ls_2")) }; runCurrent()
        s.stopped("resumed_elsewhere", "q_1", leaseId = "ls_1")
        advanceTimeBy(1_000); runCurrent()
        assertEquals(true, started); assertTrue(s.holding)
        s.stopped("transferred", "q_1", leaseId = "ls_2")
        assertFalse(s.holding)
    }

    @Test fun v028_aReturningHolderAnsweredLeaseLostWhileATransferWaitsStopsOnceAndWritesNoMore() = runTest {
        // Segno 0.28.0: a transfer waits; the phone comes back with its expired lease and gets 409 lease_lost (no lease
        // return). It stops once, does not ask for the lease again, and sends nothing more (no heartbeat, no re-grant).
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        t.failNext = 1
        advanceTimeBy(30_001); runCurrent()
        assertTrue("away: the heartbeat found no answer", s.writesFailing)
        t.answer = { SegnoClient.ConnectAnswer(409, """{"code": "lease_lost"}""", null) }
        advanceTimeBy(30_000); runCurrent()
        assertFalse(s.holding); assertEquals(1, p.stoppedCalls); assertEquals(listOf("lease_lost"), ended)
        val writes = t.writes.size; val reads = t.reads
        advanceTimeBy(300_000); runCurrent()
        assertEquals("nothing is written after lease_lost", writes, t.writes.size)
        assertEquals("and nothing is read to start again", reads, t.reads)
        s.stopped("transferred", "q_1", leaseId = "ls_1")
        assertEquals("the transfer's stop afterwards ends nothing twice", listOf("lease_lost"), ended)
    }

    // ---- a routed start to a paused holder against late views and lease_lost ----

    @Test fun aLiveViewOfTheNewQueueDoesNotKillARoutedStartToAPausedHolder() = runTest {
        // Paused holder of q_1 (confirmed); the Mac plays another album into q_2 routed here: the live view naming q_2
        // arrives while the start reads q_2. The old session ends, the start goes on.
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        p.pause(); runCurrent()
        t.queueDelayMs = { 500 }
        var started: Boolean? = null
        backgroundScope.launch { started = s.start("q_2", lease.copy(leaseId = "ls_2"), 0, 0) }; runCurrent()
        s.reconcile("q_2", "d_phone", "d_phone")
        advanceTimeBy(1_000); runCurrent()
        assertEquals(true, started); assertEquals("q_2", s.queueId); assertEquals("q_2", p.installed?.queue?.id)
    }

    @Test fun aLeaseLostForTheOldQueueDoesNotKillAStartOfTheNewOne() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.queueDelayMs = { 500 }; t.answerDelayMs = 200
        t.answer = { if (it.leaseId == "ls_1") SegnoClient.ConnectAnswer(409, """{"code": "lease_lost"}""", null)
            else SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}}""", null) }
        var started: Boolean? = null
        backgroundScope.launch { started = s.start("q_2", lease.copy(leaseId = "ls_2"), 0, 0) }; runCurrent()
        p.seek(10_000); runCurrent() // a q_1 write in flight with the revoked lease
        advanceTimeBy(1_000); runCurrent()
        assertEquals(true, started); assertEquals("q_2", s.queueId); assertTrue(p.state.value.playing)
    }

    @Test fun aStationReloadWithANewLeaseSurvivesTheOldLeasesLateLeaseLost() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_st", lease); runCurrent()
        t.answerDelayMs = 200; t.queueDelayMs = { 500 }
        t.answer = { if (it.leaseId == "ls_1") SegnoClient.ConnectAnswer(409, """{"code": "lease_lost"}""", null)
            else SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}}""", null) }
        p.seek(10_000); runCurrent() // in flight with ls_1
        backgroundScope.launch { HolderExecutor(s, p).handle(QueueCommand("c_load", "q_st", QueueCommand.LOAD, version = null,
            lease = lease.copy(leaseId = "ls_2"), index = 0, positionMs = 0), null) }; runCurrent()
        advanceTimeBy(1_000); runCurrent()
        assertTrue(s.holding); assertEquals("q_st", s.queueId); assertTrue(p.state.value.playing)
        assertTrue(ended.isEmpty())
    }

    @Test fun aStopForTheHeldQueueStopsItButNotTheStartOfAnother() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        t.queueDelayMs = { 500 }
        var started: Boolean? = null
        backgroundScope.launch { started = s.start("q_2", lease.copy(leaseId = "ls_2"), 0, 0) }; runCurrent()
        s.stopped("transferred", "q_1", leaseId = "ls_1")
        advanceTimeBy(1_000); runCurrent()
        assertEquals(true, started); assertEquals("q_2", s.queueId)
    }

    @Test fun aPauseWhileAStartReadsItsQueueInstallsItPaused() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        t.queueDelayMs = { 500 }
        val s = session(p, t)
        var started: Boolean? = null
        backgroundScope.launch { started = s.start("q_1", lease) }; runCurrent()
        s.pauseWhenStarted()
        advanceTimeBy(1_000); runCurrent()
        assertEquals(true, started); assertTrue(s.holding)
        assertFalse("the Pause after Load is not lost", p.state.value.playing)
        assertEquals(JsonPrimitive("paused"), t.writes.single().body["state"])
    }

    // ---- a walk between two Wi-Fi access points: a lost heartbeat must not cost the lease ----

    @Test fun aLostHeartbeatIsRetriedAfterTwoSecondsAndRenewsTheLeaseLongBeforeTheNextOne() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 1
        advanceTimeBy(30_001); runCurrent()
        assertTrue("the heartbeat found no answer", s.writesFailing)
        val before = t.writes.size
        advanceTimeBy(2_000); runCurrent()
        assertEquals("retried after 2 s, not after renewMs", before + 1, t.writes.size)
        assertEquals("H4: a lost write is followed by a track write", "track", t.writes.last().kind)
        assertFalse("Segno renewed the lease (any accepted write renews)", s.writesFailing)
        advanceTimeBy(27_000); runCurrent()
        assertEquals("after the success no more retries, only the regular heartbeat", before + 1, t.writes.size)
        advanceTimeBy(1_000); runCurrent()
        assertEquals("heartbeat", t.writes.last().kind)
    }

    @Test fun retriesBackOffTwoFiveTenSecondsThenTheRegularHeartbeat() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 4 // the heartbeat at 30 s and the retries at 32 s and 37 s fail, the one at 47 s too
        advanceTimeBy(30_001); runCurrent(); val n = t.writes.size
        advanceTimeBy(2_000); runCurrent(); assertEquals(n + 1, t.writes.size)
        advanceTimeBy(4_900); runCurrent(); assertEquals("next retry 5 s later", n + 1, t.writes.size)
        advanceTimeBy(100); runCurrent(); assertEquals(n + 2, t.writes.size)
        advanceTimeBy(10_000); runCurrent(); assertEquals(n + 3, t.writes.size)
        assertTrue(s.writesFailing)
        advanceTimeBy(12_000); runCurrent()
        assertEquals("then only the regular heartbeat (60 s)", n + 3, t.writes.size)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(n + 4, t.writes.size); assertFalse(s.writesFailing)
        assertEquals("track", t.writes.last().kind)
    }

    @Test fun retriesStopWhenThePhonePauses() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 100
        advanceTimeBy(30_001); runCurrent()
        p.pause(); runCurrent()
        val paused = t.writes.last()
        assertEquals("the paused write goes out as today (a track write after the lost one)", JsonPrimitive("paused"), paused.body["state"])
        val n = t.writes.size
        advanceTimeBy(120_000); runCurrent()
        assertTrue("an unanswered pause is sent again (§7.9.4)", t.writes.size > n)
        assertTrue("never a heartbeat while paused", t.writes.drop(n).all { it.body["state"] == JsonPrimitive("paused") })
        val m = t.writes.size
        advanceTimeBy(120_000); runCurrent()
        assertEquals("once the lease must have run out a paused holder sends nothing more", m, t.writes.size)
        assertTrue(s.holding)
    }

    @Test fun retriesStopWhenTheHolderEnds() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 100
        advanceTimeBy(30_001); runCurrent()
        s.stopped("stop", "q_1", "ls_1")
        val n = t.writes.size
        advanceTimeBy(120_000); runCurrent()
        assertEquals(n, t.writes.size)
    }

    @Test fun theConnectionBackWritesAtOnceAfterALostWrite() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 1
        advanceTimeBy(30_001); runCurrent()
        advanceTimeBy(500); runCurrent()
        val n = t.writes.size
        s.connectionBack("socket reopened"); runCurrent()
        assertEquals("written at once, not at the next retry or heartbeat", n + 1, t.writes.size)
        assertEquals("track", t.writes.last().kind); assertFalse(s.writesFailing)
        advanceTimeBy(5_000); runCurrent()
        assertEquals("the pending retry is not sent after the success", n + 1, t.writes.size)
    }

    @Test fun theConnectionBackWritesWhenTheLastAnswerIsOlderThanRenewMs() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        s.connectionBack("network validated"); runCurrent()
        assertEquals("a fresh answer: nothing extra to send", 1, t.writes.size)
        // The heartbeat at 30 s is answered, but not accepted: the lease was last renewed at 0 s.
        t.answer = { SegnoClient.ConnectAnswer(500, "", null) }
        advanceTimeBy(30_001); runCurrent()
        assertFalse(s.writesFailing)
        t.answer = { SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}}""", null) }
        s.connectionBack("socket reopened"); runCurrent()
        assertEquals(listOf("state", "heartbeat", "heartbeat"), t.writes.map { it.kind })
    }

    // ---- the retry of holder writes on a dead or reconnecting socket ----

    @Test fun aHolderWriteHungOnADeadSocketIsNoAnswerAfterFiveSeconds() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 60_000
        advanceTimeBy(30_001); runCurrent()
        t.answerDelayMs = 0
        advanceTimeBy(5_000); runCurrent()
        assertTrue("the hung heartbeat counts as no answer after 5 s", s.writesFailing)
        advanceTimeBy(2_000); runCurrent()
        assertFalse("its retry 2 s later renews the lease, well inside its 70 s", s.writesFailing)
        assertEquals(listOf("state", "heartbeat", "track"), t.writes.map { it.kind })
    }

    @Test fun theReconnectWriteWaitsAtMostTheBoundBehindAHungWrite() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 60_000
        advanceTimeBy(30_001); runCurrent()
        t.answerDelayMs = 0; t.failNext = 0
        advanceTimeBy(1_000); s.connectionBack("socket reopened"); runCurrent()
        assertEquals("queued behind the hung heartbeat", 2, t.writes.size)
        advanceTimeBy(4_000); runCurrent()
        assertEquals("written as soon as the hung write gave up", "track", t.writes.last().kind)
        assertFalse(s.writesFailing)
    }

    @Test fun reconnectSignalsDuringOneWriteSendOneWrite() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 1
        advanceTimeBy(30_001); runCurrent()
        t.answerDelayMs = 1_000
        s.connectionBack("network back"); s.connectionBack("network back"); s.connectionBack("socket reopened"); runCurrent()
        advanceTimeBy(10_000); runCurrent()
        assertEquals("onAvailable, validated and the fresh view: one write", listOf("state", "heartbeat", "track"), t.writes.map { it.kind })
    }

    @Test fun theConnectionBackDoesNotConfirmARoutedStartBeforeAudio() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 1
        advanceTimeBy(30_001); runCurrent()
        assertTrue(s.writesFailing)
        p.audioDelayMs = 3_000
        backgroundScope.launch { s.start("q_2", Lease(leaseId = "ls_2", renewMs = 30_000), commandId = "c_take") }
        advanceTimeBy(500); runCurrent()
        s.connectionBack("socket reopened"); runCurrent()
        assertTrue("no write with the new lease while the takeover waits for audio", t.writes.none { it.leaseId == "ls_2" })
        advanceTimeBy(3_000); runCurrent()
        assertEquals("the first write with the new lease confirms the takeover", "c_take", t.writes.first { it.leaseId == "ls_2" }.commandId)
    }

    @Test fun aFailedWriteOfAReplacedSessionLeavesTheNewOneAlone() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 1_000; t.failNext = 1
        s.local("c_old") { p.seek(5_000) }; runCurrent()
        backgroundScope.launch { s.start("q_2", Lease(leaseId = "ls_2", renewMs = 30_000)) }
        advanceTimeBy(5_000); runCurrent()
        val first = t.writes.first { it.leaseId == "ls_2" }
        assertEquals("no resync from the old session's lost write", "state", first.kind)
        assertNull("the old session's command does not ride on the new lease", first.commandId)
        assertFalse(s.writesFailing)
        val n = t.writes.size
        advanceTimeBy(20_000); runCurrent()
        assertEquals("no retry for the old session", n, t.writes.size)
    }

    @Test fun aConflictedHeartbeatIsSentAgainSoItRenewsTheLease() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.queueState = "playing"
        var conflicts = 1
        t.answer = { if (it.kind == "heartbeat" && conflicts-- > 0) SegnoClient.ConnectAnswer(409, """{"code":"version_conflict"}""", null)
            else SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}}""", null) }
        advanceTimeBy(30_001); runCurrent()
        assertEquals("a conflicted write renews nothing: sent again on the adopted version", 2, t.writes.count { it.kind == "heartbeat" })
        assertEquals(t.reads.toLong() + 5, t.writes.last().version)
    }

    @Test fun aReleaseCutShortLeavesNoRetryBehind() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 1
        advanceTimeBy(30_001); runCurrent() // a retry is due at 32 s
        t.answerDelayMs = 10_000
        val release = backgroundScope.launch { s.release() }
        advanceTimeBy(500); runCurrent()
        release.cancel() // saveOnExit's bound ran out
        val n = t.writes.size
        advanceTimeBy(20_000); runCurrent()
        assertEquals("the retry is not sent after the release", n, t.writes.size)
    }

    @Test fun thePausedHolderWritesNothingOnTheConnectionBack() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        p.pause(); runCurrent()
        val n = t.writes.size
        advanceTimeBy(120_000)
        s.connectionBack("socket reopened"); runCurrent()
        assertEquals("paused, this phone holds no lease and writes nothing (§7.9.4)", n, t.writes.size)
    }

    // ---- Segno 0.28.5 (BP-CONN-23): an expiry pauses the queue and clears the lease, no stop ----

    /** Plays, then [outageMs] without any answer (Wi-Fi gone): every heartbeat and retry finds none. */
    private suspend fun TestScope.outage(p: FakePlayer, t: FakeTransport, outageMs: Long, ended: MutableList<String> = mutableListOf()): HolderSession {
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        t.failNext = Int.MAX_VALUE
        advanceTimeBy(outageMs); runCurrent()
        assertTrue(s.writesFailing)
        t.failNext = 0
        return s
    }

    /** Segno's answers once the phone is back: [first] to the first write, then [then] to the rest. */
    private fun FakeTransport.answers(first: String, then: (Write) -> SegnoClient.ConnectAnswer) {
        var n = 0
        answer = { if (n++ == 0) SegnoClient.ConnectAnswer(409, first, null) else then(it) }
    }

    @Test fun v0285_backAfterTheLeaseRanOutAConflictShowingThePausedQueueWithoutALeaseSendsAgainAndPlaysOn() = runTest {
        // A controller's next during the outage stepped the version past the expiry's: the first write is a conflict and
        // the re-read shows Segno's expiry pause with no lease. That is no pause: send again on its version, old lease.
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = outage(p, t, 90_000, ended)
        t.queueState = "paused"; t.queueLease = null
        t.answers("""{"code":"version_conflict"}""") { SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}, "lease": {"leaseId": "ls_1", "deviceId": "d_phone"}}""", null) }
        val before = t.writes.size
        s.connectionBack("socket reopened"); runCurrent()
        assertTrue("the phone plays on", p.state.value.playing)
        assertEquals("no pause of its own", 0L, p.state.value.pauses)
        val back = t.writes.drop(before)
        assertEquals("the write and its resend", 2, back.size)
        assertEquals("the resend goes with the old lease", "ls_1", back[1].leaseId)
        assertEquals("on the re-read's version", t.reads.toLong() + 5, back[1].version)
        assertTrue(s.holding); assertFalse(s.writesFailing); assertTrue(ended.isEmpty())
        advanceTimeBy(30_001); runCurrent()
        assertEquals("heartbeats go on with the lease back", "heartbeat", t.writes.last().kind)
    }

    @Test fun v0285_theResendAnsweredLeaseLostStops() = runTest {
        // Nobody may get the lease back (another device played meanwhile, or Segno restarted): lease_lost stops.
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = outage(p, t, 90_000, ended)
        t.queueState = "paused"; t.queueLease = null
        t.answers("""{"code":"version_conflict"}""") { SegnoClient.ConnectAnswer(409, """{"code":"lease_lost"}""", null) }
        s.connectionBack("socket reopened"); runCurrent()
        assertFalse(s.holding); assertEquals(1, p.stoppedCalls); assertEquals(listOf("lease_lost"), ended)
    }

    @Test fun v0285_aLiveViewOfThePausedQueueWithoutALeaseDoesNotEndThePlayingHolder() = runTest {
        // Segno's expiry live.updated (paused, lease null, lastPlayer dropped) while the phone still plays: no stop.
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = outage(p, t, 90_000, ended)
        s.reconcile("q_1", null, "d_phone")
        assertTrue(s.holding); assertTrue(p.state.value.playing); assertTrue(ended.isEmpty())
    }

    @Test fun v0285_aStopNamingTheExpiredLeaseStillStops() = runTest {
        // A grant elsewhere stops this phone with leaseId = its expired lease (BP-CONN-23); another lease's stop is ignored.
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = outage(p, t, 90_000, ended)
        s.stopped("resumed_elsewhere", "q_1", leaseId = "ls_other")
        assertTrue(s.holding)
        s.stopped("resumed_elsewhere", "q_1", leaseId = "ls_1")
        assertFalse(s.holding); assertEquals(listOf("resumed_elsewhere"), ended)
    }

    @Test fun aSessionSwapReleasesThroughTheEndedSessionsClientAndStopsAtOnce() = runTest {
        // On a swap A → B the session's transport already reads B's client; A's release must go to A.
        val p = FakePlayer(); val next = FakeTransport(); val ended = FakeTransport()
        val endedReasons = mutableListOf<String>()
        val s = session(p, next, endedReasons)
        s.start("q_1", lease); runCurrent()
        val nextWrites = next.writes.size
        val release = s.detach(ended)
        assertNotNull(release)
        assertFalse("nothing is held from the swap on (B's viewer shows at once)", s.holding)
        assertEquals("the engine stopped", 1, p.stoppedCalls)
        assertEquals(listOf("session ended"), endedReasons)
        release!!()
        val w = ended.writes.single()
        assertEquals("state", w.kind); assertEquals(JsonPrimitive(true), w.body["release"]); assertEquals("ls_1", w.leaseId)
        assertEquals("stopped", (w.body["state"] as JsonPrimitive).content)
        assertNull("no If-Match (§7.6), so a version stepped meanwhile cannot refuse the release", w.version)
        advanceTimeBy(60_000); runCurrent()
        assertEquals("nothing went through the next session's client", nextWrites, next.writes.size)
        assertNull("nothing held: nothing to release", s.detach(ended))
    }

    @Test fun aReleaseRefusedByTheEndedSessionIsOnlyLogged() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = FakeTransport()
        var unauthorized = 0
        val s = HolderSession(backgroundScope, p, t, onUnauthorized = { unauthorized++ }, nowMs = { currentTime }).also { runCurrent() }
        s.start("q_1", lease); runCurrent()
        ended.answer = { SegnoClient.ConnectAnswer(401, "{}", null) }
        s.detach(ended)!!()
        assertEquals("the ended session's 401 is not the next session's", 0, unauthorized)
        ended.failNext = 1
        s.start("q_1", lease); runCurrent()
        s.detach(ended)!!()
        assertFalse(s.holding)
    }

    @Test fun aSessionEndingDuringAStartsReadDropsTheStart() = runTest {
        // A's start waits for its queue read; the swap to B (or sign-out) must supersede it, so the late read
        // neither installs nor plays A under B, nor writes A's lease through B's client.
        val p = FakePlayer(); val next = FakeTransport(); val ended = FakeTransport()
        next.queueDelayMs = { 1_000 }
        val s = session(p, next)
        val started = backgroundScope.async { s.start("q_1", lease, commandId = "c_1") }
        runCurrent()
        assertNull("nothing held yet: nothing to release", s.detach(ended))
        advanceTimeBy(5_000); runCurrent()
        assertFalse(started.await())
        assertNull("nothing installed", p.installed)
        assertFalse(p.state.value.playing); assertFalse(s.holding)
        assertTrue("nothing written through either client", next.writes.isEmpty() && ended.writes.isEmpty())
    }

    @Test fun aWriteQueuedBehindTheLockIsDroppedOnceItsSessionEnded() = runTest {
        // A's track write waits behind a write in flight; the session ends and B starts: it must not go out
        // with B's lease.
        val p = FakePlayer(); val t = FakeTransport(); val ended = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 1_000
        p.seek(5_000); runCurrent()
        p.next(); runCurrent()
        s.detach(ended)
        t.answerDelayMs = 0
        assertTrue(s.start("q_2", Lease(leaseId = "ls_2", deviceId = "d_phone", renewMs = 30_000)))
        advanceTimeBy(5_000); runCurrent()
        assertTrue("A's track write never went out (neither with A's lease nor B's)", t.writes.none { it.kind == "track" })
        assertEquals("B's start write", "ls_2", t.writes.last().leaseId)
    }

    @Test fun aReleaseQueuedBehindTheLockIsDroppedOnceItsSessionEnded() = runTest {
        // A's finished release waits behind a slow write; the session ends and B starts: the release must
        // not go out with B's lease (it would end B's session on Segno).
        val p = FakePlayer(); val t = FakeTransport(); val ended = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 1_000
        p.seek(5_000); runCurrent()
        p.state.value = p.state.value.copy(playing = false, finished = true); runCurrent()
        s.detach(ended)
        t.answerDelayMs = 0
        assertTrue(s.start("q_2", Lease(leaseId = "ls_2", deviceId = "d_phone", renewMs = 30_000)))
        advanceTimeBy(5_000); runCurrent()
        assertTrue("no release with B's lease", t.writes.none { it.leaseId == "ls_2" && it.has("release") })
        assertTrue(s.holding); assertEquals("q_2", s.queueId)
    }

    @Test fun aHeldQueueEmptiedByARemoveIsReleasedAsAtItsEnd() = runTest {
        // As the Mac's heldQueueEmptied: the last song removed (here or elsewhere), `items` read an empty
        // list: the player stops and the lease goes back with stopped/release/finished, as at the end of the queue.
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        t.queueItems = emptyList()
        s.adoptItems(minVersion = null); runCurrent()
        val w = t.writes.last()
        assertEquals("stopped", (w.body["state"] as JsonPrimitive).content)
        assertEquals(JsonPrimitive(true), w.body["release"]); assertEquals(JsonPrimitive(true), w.body["finished"])
        assertNull("items is a notice: nothing confirms it (§7.9.9)", w.commandId)
        assertFalse(s.holding); assertEquals(1, p.stoppedCalls); assertFalse(p.state.value.playing)
        assertEquals(listOf("finished"), ended)
        val count = t.writes.size
        advanceTimeBy(120_000); runCurrent()
        assertEquals("no heartbeats after", count, t.writes.size)
    }

    @Test fun aConflictWhoseQueueIsNowEmptyReleasesInsideTheWriteLock() = runTest {
        // The empty list can also come with a version_conflict's re-read, inside the write lock.
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        var conflicted = false
        t.answer = { w -> if (!conflicted && w.kind == "seek") { conflicted = true; SegnoClient.ConnectAnswer(409, """{"code":"version_conflict"}""", null) }
            else SegnoClient.ConnectAnswer(200, """{"version": ${(w.version ?: 0) + 1}}""", null) }
        t.queueItems = emptyList()
        p.seek(3_000); runCurrent()
        val w = t.writes.last()
        assertEquals(JsonPrimitive(true), w.body["release"]); assertEquals(JsonPrimitive(true), w.body["finished"])
        assertFalse(s.holding); assertEquals(1, p.stoppedCalls); assertEquals(listOf("finished"), ended)
    }

    @Test fun anEmptiedReleaseThatConflictsIsSentOnceMore() = runTest {
        // As release(): a version_conflict on the emptied release (an Undo or another device's edit came
        // in between the read and the release) re-reads the version and sends the release again, not leaving the lease.
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        var conflicted = false
        t.answer = { w -> if (!conflicted && w.has("release")) { conflicted = true; SegnoClient.ConnectAnswer(409, """{"code":"version_conflict"}""", null) }
            else SegnoClient.ConnectAnswer(200, """{"version": ${(w.version ?: 0) + 1}}""", null) }
        t.queueItems = emptyList()
        s.adoptItems(minVersion = null); runCurrent()
        val releases = t.writes.filter { it.has("release") }
        assertEquals("sent once more after the conflict", 2, releases.size)
        assertEquals("on the re-read version", 5L + t.reads, releases.last().version)
        assertEquals(JsonPrimitive(true), releases.last().body["finished"])
        assertFalse(s.holding); assertEquals(listOf("finished"), ended)
    }

    @Test fun aStaleEmptiedItemsLeavesTheNewSessionsCommandAlone() = runTest {
        // Items for the old session read an empty list and wait for the write lock while a routed start
        // takes over; it must not release the new session or touch its pending command.
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 1_000
        p.seek(2_000); runCurrent() // a slow write holds the lock
        t.queueItems = emptyList()
        launch { s.adoptItems(minVersion = null) }; runCurrent()
        t.queueItems = listOf("so_0", "so_1", "so_2")
        launch { s.start("q_2", Lease(leaseId = "ls_2", deviceId = "d_phone", renewMs = 30_000), commandId = "c_2") }; runCurrent()
        t.answerDelayMs = 0
        advanceTimeBy(5_000); runCurrent()
        val startWrite = t.writes.first { it.leaseId == "ls_2" }
        assertEquals("c_2", startWrite.commandId)
        assertTrue(t.writes.none { it.has("release") })
        assertTrue(s.holding); assertEquals("q_2", s.queueId)
    }

    @Test fun aListFollowLeavesARoutedCommandWaitingForItsWriteAlone() = runTest {
        // A routed seek waits behind a slow write; a list follow (items with no command) finishes its read
        // meanwhile: it must not clear the seek's command, or Segno never hears it answered (no_answer).
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 1_000
        p.seek(2_000); runCurrent() // a slow write holds the lock
        s.local("c_seek") { p.seek(4_000) }; runCurrent()
        launch { s.adoptItems(minVersion = null) }; runCurrent()
        t.answerDelayMs = 0
        advanceTimeBy(5_000); runCurrent()
        assertEquals("the routed command rides on exactly one write", 1, t.writes.count { it.commandId == "c_seek" })
        assertTrue(s.holding)
    }

    @Test fun aNewerListReadDuringAWriteIsAdoptedAfterItsAnswer() = runTest {
        // A list follow's read (v20) finishes while a slow write (If-Match v11, answered v12) holds the lock: adopted
        // before that answer, the answer would set the version back to v12 and the next write send a stale If-Match.
        val p = FakePlayer(); val inner = FakeTransport()
        var version = 10L
        var items = listOf("so_0", "so_1", "so_2")
        val t = object : HolderTransport by inner {
            override suspend fun queue(id: String) = QueueWithSongs(SegnoQueue(id, items = items, currentIndex = 0,
                version = version, state = "playing"), emptyMap())
        }
        val s = HolderSession(backgroundScope, p, t).also { runCurrent() }
        s.start("q_1", lease); runCurrent()
        inner.answerDelayMs = 1_000
        p.seek(2_000); runCurrent() // the slow write holds the lock
        val before = inner.writes.size
        version = 20; items = listOf("so_0", "so_9")
        val adopted = p.adopted
        launch { s.adoptItems(minVersion = null) }; runCurrent()
        assertEquals("not adopted while the write is in flight", adopted, p.adopted)
        inner.answerDelayMs = 0
        advanceTimeBy(5_000); runCurrent()
        assertEquals(adopted + 1, p.adopted); assertEquals(listOf("so_0", "so_9"), s.items)
        assertEquals("v20 kept over the slow write's answer", 20L, s.version)
        p.seek(3_000); runCurrent()
        assertEquals("the write after the adoption goes on the adopted version", 20L, inner.writes.drop(before).single().version)
        assertEquals(21L, s.version)
    }

    // ---- a lease of the old process, released on the first contact after a restart ----

    private fun view(lease: Lease?, catchingUp: Boolean = false, lostAtMs: Long? = null, state: String = "playing") = LiveState(
        LiveSnapshot("q_1", SegnoQueue("q_1", items = listOf("so_0"), version = 9, state = state, lease = lease)),
        catchingUp = catchingUp, lostAtMs = lostAtMs)
    private val ours = Lease(leaseId = "ls_old", deviceId = "d_phone")

    @Test fun theFirstViewDecidesWhetherTheOwnGetIsNeeded() {
        // The first fresh view is a live.updated (no leaseId); it already names the holder and the state.
        val firstView = ours.copy(leaseId = null)
        assertEquals("our playing lease: the own GET decides", "q_1", staleLeaseSuspect(view(firstView), "d_phone")?.id)
        assertNull("paused: no lease to hand back (BP-LEASE-03), no GET", staleLeaseSuspect(view(firstView, state = "paused"), "d_phone"))
        assertNull("another device plays: no GET", staleLeaseSuspect(view(Lease(leaseId = null, deviceId = "d_mac")), "d_phone"))
        assertNull("no lease: no GET", staleLeaseSuspect(view(null), "d_phone"))
        assertNull("no live queue: no GET", staleLeaseSuspect(LiveState(null, catchingUp = false), "d_phone"))
    }

    @Test fun aLaterFreshViewChecksTheFirstContactAgainBeforeTheOwnGet() {
        // The own GET did not decide (stale store, a failed read); the next fresh view tries again only while it
        // still shows this phone holding the first queue as playing.
        val held = ours.copy(leaseId = null)
        val gate = StaleLeaseGate<String>()
        val first = gate.freshView(view(held), "d_phone", "session 1")
        assertEquals("q_1", first?.queueId); assertEquals(9L, first?.version)
        assertSame("still ours and playing: the same first contact again", first, gate.freshView(view(held), "d_phone", "session 1"))
        assertFalse(gate.done)
        assertNull("paused since: no lease to hand back, decided without a GET", gate.freshView(view(held, state = "paused"), "d_phone", "session 1"))
        assertTrue(gate.done)
        assertNull("a lease that comes back later is a new grant", gate.freshView(view(held), "d_phone", "session 1"))

        val moved = StaleLeaseGate<String>().apply { freshView(view(held), "d_phone", "s") }
        assertNull("another device holds since", moved.freshView(view(Lease(leaseId = null, deviceId = "d_mac")), "d_phone", "s"))
        assertTrue(moved.done)
        val other = StaleLeaseGate<String>().apply { freshView(view(held), "d_phone", "s") }
        val otherQueue = LiveState(LiveSnapshot("q_2", SegnoQueue("q_2", items = listOf("so_0"), version = 1, state = "playing", lease = held)), catchingUp = false)
        assertNull("another queue is live since", other.freshView(otherQueue, "d_phone", "s"))
        assertTrue(other.done)
        val none = StaleLeaseGate<String>()
        assertNull("the first view shows no lease of ours", none.freshView(view(null), "d_phone", "s"))
        assertTrue(none.done)
    }

    @Test fun staleOwnLeaseOnlyWhenSegnoShowsUsPlayingAndNothingHereActsOnIt() {
        assertEquals("q_1", staleOwnLease(view(ours), "d_phone", busy = false, playing = false, acted = false)?.id)
        assertNull("a holder session or a start in flight", staleOwnLease(view(ours), "d_phone", busy = true, playing = false, acted = false))
        assertNull("the engine plays (resumed before contact, own music)", staleOwnLease(view(ours), "d_phone", busy = false, playing = true, acted = false))
        assertNull("a command sent or received: its grant may be on its way", staleOwnLease(view(ours), "d_phone", busy = false, playing = false, acted = true))
        assertNull("a paused queue has no lease to hand back", staleOwnLease(view(ours, state = "paused"), "d_phone", false, false, false))
        assertNull("another device holds", staleOwnLease(view(Lease(leaseId = null, deviceId = "d_mac")), "d_phone", false, false, false))
        assertNull("no lease", staleOwnLease(view(null), "d_phone", false, false, false))
        assertNull("no leaseId to release with (a live.updated)", staleOwnLease(view(ours.copy(leaseId = null)), "d_phone", false, false, false))
        assertNull("a view restored from disk", staleOwnLease(view(ours, catchingUp = true), "d_phone", false, false, false))
        assertNull("contact lost", staleOwnLease(view(ours, lostAtMs = 1), "d_phone", false, false, false))
    }

    @Test fun releaseStaleIsAPausedReleaseAtTheRecordedPlaceWithVersionZero() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        assertTrue(s.releaseStale("q_1", "ls_old", 9, 61_000))
        val w = t.writes.single()
        assertEquals("state", w.kind); assertEquals("ls_old", w.leaseId); assertEquals(9L, w.version)
        assertEquals(JsonPrimitive("paused"), w.body["state"]); assertEquals(JsonPrimitive(true), w.body["release"])
        assertEquals("Segno's last recorded place, so nothing is credited", JsonPrimitive(61_000L), w.body["positionMs"])
        assertFalse(s.holding)
        t.answer = { SegnoClient.ConnectAnswer(409, """{"code": "version_conflict"}""", null) }
        assertFalse("a grant or write since first contact keeps the lease", s.releaseStale("q_1", "ls_old", 9, 61_000))
    }

    @Test fun releaseStaleNeverWhileHoldingOrStarting() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        t.queueDelayMs = { 1_000 }
        val start = async { s.start("q_1", lease) }
        runCurrent()
        assertTrue(s.busy)
        assertFalse("a start reads its queue", s.releaseStale("q_1", "ls_1", 9, 0))
        advanceTimeBy(1_001); runCurrent()
        assertTrue(start.await())
        val writes = t.writes.size
        assertFalse("held", s.releaseStale("q_1", "ls_1", 9, 0))
        assertEquals(writes, t.writes.size)
        assertFalse(t.writes.any { it.body["release"] != null })
    }

    @Test fun releaseStaleLeaseDecidesOnTheGetAfterItsAnswer() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        val answer = view(ours).snapshot!!
        assertNull("no answer: undecided, the next fresh view tries again", s.releaseStaleLease({ null }, "d_phone", "q_1", 9, { false }, { false }))
        var acted = false
        assertEquals("a command arrived during the read", false, s.releaseStaleLease({ acted = true; answer }, "d_phone", "q_1", 9, { false }, { acted }))
        assertEquals(false, s.releaseStaleLease({ answer }, "d_phone", "q_1", 9, { true }, { false }))
        assertEquals("v0 came from another queue", false, s.releaseStaleLease({ answer }, "d_phone", "q_0", 9, { false }, { false }))
        assertTrue(t.writes.isEmpty())
        assertEquals(true, s.releaseStaleLease({ answer }, "d_phone", "q_1", 7, { false }, { false }))
        assertEquals("If-Match is v0, not the GET's version", 7L, t.writes.single().version)
    }

    /**
     * Against the fake Segno (§7.1, §7.9.4): the first fresh view is a `live.updated`, one object for all
     * devices without `leaseId` (here the Mac's view); its version is v0. The phone's own `GET /live` shows the `leaseId`,
     * and the release pauses at the recorded place. A grant since v0 (same `leaseId`, version step, as a routed start)
     * makes it a conflict and the lease stays.
     */
    @Test fun staleLeaseReleasedThroughTheGetAgainstTheFakeSegno() = runTest {
        var now = 1_000_000L
        val fake = io.github.segno_app.core.testing.FakeSegnoQueues { now }
        fake.addAlbum("al_1", "One", "so_1", "so_2")
        val old = fake.device("d_phone", "Phone")
        val id = old.create("Q", listOf("so_1", "so_2"))
        assertEquals(200, old.play(id, positionMs = 10_000).status)
        now += 30_000 // the old process died after its last heartbeat; Segno extrapolates to 40 s
        val phone = LiveCommands(SegnoClient("https://segno.test", "synthetic-token", fake.client("d_phone", "Phone")).connectTransport())
        val mac = LiveCommands(SegnoClient("https://segno.test", "synthetic-token", fake.client("d_mac", "Mac")).connectTransport())
        val first = mac.live()!!
        assertNull("the first fresh view has no leaseId", first.queue?.lease?.leaseId)
        assertNull("so it alone never releases", staleOwnLease(LiveState(first, catchingUp = false), "d_phone", false, false, false))
        assertEquals("but it shows the phone's playing lease: the own GET follows", id,
            staleLeaseSuspect(LiveState(first, catchingUp = false), "d_phone")?.id)
        val v0 = first.queue!!.version
        val s = session(FakePlayer(), holderTransport { SegnoClient("https://segno.test", "synthetic-token", fake.client("d_phone", "Phone")) })
        assertNull("the Mac never releases the phone's lease", staleOwnLease(LiveState(mac.live()!!, catchingUp = false), "d_mac", false, false, false))

        // A grant since first contact: the same leaseId, the version steps (a routed start to this phone).
        val leaseId = old.lease(id)
        assertEquals(200, old.play(id).status)
        assertEquals(leaseId, fake.queue(id)!!.leaseId)
        assertEquals("the conflict keeps the lease", false, s.releaseStaleLease(phone::live, "d_phone", id, v0, { false }, { false }))
        assertEquals(leaseId, fake.queue(id)!!.leaseId)

        // Nothing since first contact: released through the phone's own GET, at the recorded place.
        val v1 = mac.live()!!.queue!!.version
        val recorded = phone.live()!!.queue!!.positionMs
        now += 20_000
        assertEquals(true, s.releaseStaleLease(phone::live, "d_phone", id, v1, { false }, { false }))
        val q = fake.queue(id)!!
        assertNull(q.leaseId)
        assertEquals("paused", q.state)
        assertEquals("Segno's last recorded place, not the extrapolated one", recorded, q.positionMs)
    }

    // ---- Segno v0.39.0: a pause ends the lease (§7.9.4, BP-LEASE-03), track causes (§7.6, BP-CONN-36), items (§7.9.9) ----

    @Test fun aPauseEndsTheLeaseAndTheQueueWaitsPausedHereWritingNothing() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        assertTrue(s.leased); assertFalse(s.pausedHere.value)
        p.pause(); runCurrent()
        assertEquals(JsonPrimitive("paused"), t.writes.last().body["state"])
        assertTrue("the queue stays in the player", s.holding)
        assertFalse("the answer's `lease: null` ended it", s.hasLease)
        assertFalse(s.leased); assertTrue(s.pausedHere.value)
        val n = t.writes.size
        p.jump(2, 0); p.seek(4_000); runCurrent()
        advanceTimeBy(120_000); runCurrent()
        assertEquals("no lease: nothing is written", n, t.writes.size)
        assertTrue(ended.isEmpty())
    }

    /** §7.9.4: the phone's own Play waits for its paused write's answer; a late pause would end the fresh lease. */
    @Test fun aPlayHereWaitsForThePausedWritesAnswer() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 4_000
        p.pause(); runCurrent()
        var settled = false
        launch { s.awaitPauseAnswered(); settled = true }
        advanceTimeBy(3_900); runCurrent()
        assertFalse("the paused write is still in flight", settled)
        advanceTimeBy(200); runCurrent()
        assertTrue("answered: Play may go", settled)
        assertFalse(s.hasLease)
        var playing = false
        t.answerDelayMs = 0
        launch { s.awaitPauseAnswered(); playing = true }; runCurrent()
        assertTrue("nothing in flight: no wait", playing)
    }

    @Test fun aRoutedPlayWithAFreshLeaseResumesThePausedQueue() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        p.pause(); runCurrent()
        val reads = t.reads
        HolderExecutor(s, p).handle(QueueCommand("c_play", "q_1", QueueCommand.PLAY, version = null, lease = lease.copy(leaseId = "ls_2")), null); runCurrent()
        assertTrue(p.state.value.playing)
        assertEquals("Segno's place is read, it may have moved while paused", reads + 1, t.reads)
        val w = t.writes.last()
        assertEquals(JsonPrimitive("playing"), w.body["state"]); assertEquals("ls_2", w.leaseId); assertEquals("c_play", w.commandId)
        assertTrue(s.leased); assertFalse(s.pausedHere.value)
        advanceTimeBy(30_001); runCurrent()
        assertEquals("heartbeat", t.writes.last().kind); assertEquals("ls_2", t.writes.last().leaseId)
    }

    @Test fun aPlayHereAnswersLeaseCarriesThePausedQueueOn() = runTest {
        // ConnectPlayback.outcome's same-song path: the own Play's `play_here` lease, then the engine plays.
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        p.pause(); runCurrent()
        s.resumeHeld(live(positionMs = 1_500), lease.copy(leaseId = "ls_3")); runCurrent()
        assertEquals("ls_3", t.writes.last().leaseId); assertEquals(JsonPrimitive("playing"), t.writes.last().body["state"])
        assertEquals("within the tolerance: no seek", 0L, p.state.value.seeks)
    }

    private fun live(positionMs: Long, version: Long = 20) = SegnoQueue("q_1", items = listOf("so_0", "so_1", "so_2"),
        currentIndex = 0, version = version, positionMsAt = positionMs, state = "playing")

    @Test fun aPlayHereResumesAtSegnosPlaceInTheSameSong() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        p.pause(); runCurrent()
        s.resumeHeld(live(positionMs = 90_000), lease.copy(leaseId = "ls_3")); runCurrent()
        assertEquals("a seek made elsewhere while paused", 90_000L, p.state.value.positionMs)
        val w = t.writes.last()
        assertEquals(JsonPrimitive("playing"), w.body["state"]); assertEquals(JsonPrimitive(90_000L), w.body["positionMs"])
        assertEquals("ls_3", w.leaseId); assertTrue(s.leased)
    }

    @Test fun aPlayHereThatMayNotPlayIsWrittenPausedAndEndsItsLease() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val player = object : HolderPlayer by p { override fun play() {} } // audio focus denied
        val s = HolderSession(backgroundScope, player, t, nowMs = { currentTime }).also { runCurrent() }
        s.start("q_1", lease); runCurrent()
        p.pause(); runCurrent()
        s.resumeHeld(live(positionMs = 1_000), lease.copy(leaseId = "ls_3")); runCurrent()
        assertEquals(JsonPrimitive("paused"), t.writes.last().body["state"]); assertEquals("ls_3", t.writes.last().leaseId)
        assertTrue(s.pausedHere.value); assertFalse(s.hasLease)
    }

    /** §7.9.9: a routed Play to the phone paused here is confirmed by audio only. */
    @Test fun aRoutedPlayToThePausedQueueWithoutAudioAnswersCannotPlay() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        p.pause(); runCurrent()
        p.audio = false
        HolderExecutor(s, p).handle(QueueCommand("c_play", "q_1", QueueCommand.PLAY, version = null, lease = lease.copy(leaseId = "ls_2")), null); runCurrent()
        val answers = t.writes.filter { it.commandId == "c_play" }
        assertEquals(listOf(HolderSession.CANNOT_PLAY), answers.map { it.error }); assertEquals("ls_2", answers.single().leaseId)
        assertEquals(listOf(HolderSession.CANNOT_PLAY), ended)
    }

    /** §7.9.4: a pause still in flight when the phone plays again is not sent again after its conflict. */
    @Test fun aPauseOvertakenByTheResumeIsNotSentAgain() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 1_000
        t.answers("""{"code": "version_conflict"}""") { SegnoClient.ConnectAnswer(200, """{"version": ${(it.version ?: 0) + 1}}""", null) }
        p.pause(); runCurrent()
        // Segno granted the Play first (the lease goes on, the version stepped).
        s.resumeHeld(live(positionMs = 1_000), lease); runCurrent()
        advanceTimeBy(5_000); runCurrent()
        assertEquals("the pause went out once", 1, t.writes.count { it.body["state"] == JsonPrimitive("paused") })
        assertEquals(JsonPrimitive("playing"), t.writes.last().body["state"])
        assertTrue(p.state.value.playing); assertTrue(s.leased)
        advanceTimeBy(31_000); runCurrent()
        assertEquals("heartbeat", t.writes.last().kind)
    }

    @Test fun aPauseQueuedBehindASlowWriteIsDroppedOnceThePhonePlaysAgain() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 3_000
        p.seek(5_000); runCurrent()
        p.pause(); runCurrent()
        s.resumeHeld(live(positionMs = 5_000), lease.copy(leaseId = "ls_2")); runCurrent()
        advanceTimeBy(10_000); runCurrent()
        assertTrue("no pause under the fresh lease", t.writes.none { it.body["state"] == JsonPrimitive("paused") })
        assertEquals("ls_2", t.writes.last().leaseId); assertTrue(s.leased)
    }

    /** Playing again without a fresh lease when the pause's answer ends the old one: no lease, no playing. */
    @Test fun theLeaseEndingUnderAPlayerThatPlaysAgainPausesIt() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 1_000
        p.pause(); runCurrent()
        p.play(); runCurrent()
        advanceTimeBy(10_000); runCurrent()
        assertFalse(p.state.value.playing); assertTrue(s.pausedHere.value); assertFalse(s.hasLease)
        assertTrue(ended.isEmpty())
    }

    /** §7.9.4: the pause got through and only its answer was lost, or the lease ran out: the queue stays paused here. */
    @Test fun aRepeatedPauseAnsweredLeaseLostKeepsThePausedQueue() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        t.failNext = 1
        p.pause(); runCurrent()
        t.answer = { SegnoClient.ConnectAnswer(409, """{"code": "lease_lost"}""", null) }
        advanceTimeBy(2_100); runCurrent()
        assertTrue(s.pausedHere.value); assertFalse(s.hasLease)
        assertTrue(ended.isEmpty()); assertEquals(0, p.stoppedCalls)
        val n = t.writes.size
        advanceTimeBy(120_000); runCurrent()
        assertEquals("answered: not sent again", n, t.writes.size)
    }

    /** §7.9.4: a conflict is no answer to the pause; it goes again also when the queue could not be read. */
    @Test fun aConflictedPauseWhoseReReadFailsIsSentAgain() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        var fail = false
        val transport = object : HolderTransport by t { override suspend fun queue(id: String) = if (fail) null else t.queue(id) }
        val s = session(p, transport)
        s.start("q_1", lease); runCurrent()
        val ok = t.answer
        t.answer = { SegnoClient.ConnectAnswer(409, """{"code": "version_conflict"}""", null) }; fail = true
        p.pause(); runCurrent()
        assertTrue("not answered yet", s.hasLease)
        var settled = false
        launch { s.awaitPauseAnswered(); settled = true }; runCurrent()
        assertFalse(settled)
        t.answer = ok; fail = false
        advanceTimeBy(2_100); runCurrent()
        assertTrue(settled); assertFalse(s.hasLease)
        assertEquals(JsonPrimitive("paused"), t.writes.last().body["state"])
    }

    /** The older lease's late answer does not count for the pause of the fresh one. */
    @Test fun aLateAnswerToTheReplacedLeaseLeavesTheFreshLeasesPauseAlone() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 1_000
        t.answer = { if (it.leaseId == "ls_1") SegnoClient.ConnectAnswer(409, """{"code": "lease_lost"}""", null)
            else SegnoClient.ConnectAnswer(200, """{"version": 30}""", null) }
        p.pause(); runCurrent()
        s.resumeHeld(live(positionMs = 1_000), lease.copy(leaseId = "ls_2")); runCurrent()
        p.pause(); runCurrent()
        advanceTimeBy(5_000); runCurrent()
        val w = t.writes.last()
        assertEquals("ls_2", w.leaseId); assertEquals(JsonPrimitive("paused"), w.body["state"])
        assertTrue(s.pausedHere.value); assertFalse("the fresh lease ended with its pause", s.hasLease)
        assertTrue(ended.isEmpty())
    }

    /** §7.9.5: Segno routes a Play without a lease while it has not seen this phone's pause. */
    @Test fun aRoutedPlayWithoutALeaseBeforeThePauseArrivesIsConfirmedByAudioOnly() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 1
        p.pause(); runCurrent()
        p.audio = false
        HolderExecutor(s, p).handle(QueueCommand("c_play", "q_1", QueueCommand.PLAY, version = null), null); runCurrent()
        val answer = t.writes.single { it.commandId == "c_play" }
        assertEquals(HolderSession.CANNOT_PLAY, answer.error); assertEquals("ls_1", answer.leaseId)
    }

    /** A routed start that could not read its queue changes nothing: the pause it overtook still goes out, on its own lease. */
    @Test fun aFailedRoutedStartLeavesThePausedQueueAndItsPauseAsTheyWere() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        var fail = false
        val transport = object : HolderTransport by t { override suspend fun queue(id: String) = if (fail) null else t.queue(id) }
        val s = session(p, transport)
        val x = HolderExecutor(s, p)
        s.start("q_1", lease); runCurrent()
        t.failNext = 1; fail = true
        p.pause(); runCurrent()
        x.handle(QueueCommand("c_play", "q_1", QueueCommand.PLAY, version = null, lease = lease.copy(leaseId = "ls_2")), null); runCurrent()
        assertEquals("unreachable", t.writes.last().error)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(JsonPrimitive("paused"), t.writes.last().body["state"]); assertEquals("ls_1", t.writes.last().leaseId)
        assertTrue(s.pausedHere.value); assertFalse(s.hasLease)
        x.handle(QueueCommand("c_load", "q_1", QueueCommand.LOAD, version = null, index = 0, lease = lease.copy(leaseId = "ls_3")), null); runCurrent()
        assertFalse("the refused lease is not kept", s.hasLease); assertTrue(s.pausedHere.value)
    }

    /** §7.9.9: a queue read that outlasts Segno's wait ends the routed start; nothing plays late. */
    @Test fun aRoutedStartWhoseQueueReadOutlastsTheDeadlineIsAnsweredUnreachable() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        t.queueDelayMs = { 60_000 }
        HolderExecutor(s, p).handle(QueueCommand("c_l", "q_1", QueueCommand.LOAD, version = null, index = 0, lease = lease,
            expiresAtMs = 105_000), serverTimeMs = 100_000)
        assertEquals("the read ends with the command", 5_000L, currentTime)
        assertEquals("unreachable", t.writes.single().error); assertEquals("c_l", t.writes.single().commandId)
        assertNull(p.installed); assertFalse(s.busy)
    }

    @Test fun thePausedQueueFollowsAPlaceSegnoMovedItselfWithoutWriting() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        p.pause(); runCurrent()
        val n = t.writes.size
        val moved = SegnoQueue("q_1", items = listOf("so_0", "so_1", "so_2"), currentIndex = 2, version = s.version!! + 1,
            positionMsAt = 0, state = "paused")
        s.reconcile("q_1", null, "d_phone", moved); runCurrent()
        assertEquals("§7.9.4: Segno applied a next while paused; the player goes there", 2, p.state.value.index)
        assertFalse(p.state.value.playing)
        assertEquals(n, t.writes.size)
        assertTrue(s.holding)
    }

    @Test fun theResumeWindowEndingEndsThePausedQueueAndLetGoKeepsThePlayer() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = mutableListOf<String>()
        val s = session(p, t, ended)
        s.start("q_1", lease); runCurrent()
        s.windowOver()
        assertTrue("playing: no window to end", s.holding)
        p.pause(); runCurrent()
        val n = t.writes.size
        s.windowOver()
        assertFalse(s.holding); assertEquals(1, p.stoppedCalls); assertEquals(listOf("resume window over"), ended)
        assertEquals(n, t.writes.size)

        s.start("q_1", lease); runCurrent()
        p.pause(); runCurrent()
        assertTrue("Play without an answer: the session lets go", s.letGo())
        assertFalse(s.holding); assertEquals("the songs stay in the player", 1, p.stoppedCalls)
        assertNull("nothing to release", s.detach(t))
    }

    @Test fun aSignOutWhilePausedReleasesNothing() = runTest {
        val p = FakePlayer(); val t = FakeTransport(); val ended = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        p.pause(); runCurrent()
        assertNull("no lease: nothing to release", s.detach(ended))
        assertFalse(s.holding)
        s.start("q_1", lease); runCurrent()
        p.pause(); runCurrent()
        val n = t.writes.size
        s.release()
        assertEquals("release writes nothing without a lease", n, t.writes.size)
        assertFalse(s.holding)
    }

    @Test fun everyTrackWriteSaysWhyTheItemChanged() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        val x = HolderExecutor(s, p)
        s.start("q_1", lease, index = 0); runCurrent()
        fun cause() = (t.writes.last().body["cause"] as JsonPrimitive).content
        p.state.value = p.state.value.copy(index = 1, songId = "so_1", positionMs = 0, advances = 1); runCurrent()
        assertEquals("the song ended and the next one started", TrackCause.AUTO, cause())
        p.state.value = p.state.value.copy(advances = 2, repeatOne = true); runCurrent()
        assertEquals("track", t.writes.last().kind)
        assertEquals("repeat one started it again", TrackCause.REPEAT, cause())
        s.byHand(TrackCause.NEXT) { p.next() }; runCurrent()
        assertEquals(TrackCause.NEXT, cause())
        x.handle(QueueCommand("c_j", "q_1", QueueCommand.JUMP, version = null, index = 0), null); runCurrent()
        assertEquals(TrackCause.JUMP, cause()); assertEquals("c_j", t.writes.last().commandId)
        x.handle(QueueCommand("c_n", "q_1", QueueCommand.NEXT, version = null), null); runCurrent()
        assertEquals(TrackCause.NEXT, cause())
        x.handle(QueueCommand("c_p", "q_1", QueueCommand.PREVIOUS, version = null), null); runCurrent()
        assertEquals(TrackCause.PREVIOUS, cause())
        s.byHand(TrackCause.NEXT) { p.seek(1_000); true }; runCurrent()
        p.jump(2, 0); runCurrent()
        assertEquals("a press that became a seek leaves nothing behind", TrackCause.AUTO, cause())
        s.byHand(TrackCause.NEXT) { false }; runCurrent()
        p.jump(0, 0); runCurrent()
        assertEquals("a refused Next (at the end) leaves nothing behind", TrackCause.AUTO, cause())
        // A lost track write: the re-report carries its cause; once accepted, a later re-report is `resume`.
        t.failNext = 1
        s.byHand(TrackCause.PREVIOUS) { p.jump(1, 0); true }; runCurrent()
        p.seek(2_000); runCurrent()
        assertEquals("track", t.writes.last().kind); assertEquals(TrackCause.PREVIOUS, cause())
        t.failNext = 1
        p.seek(3_000); runCurrent()
        p.seek(4_000); runCurrent()
        assertEquals("track", t.writes.last().kind); assertEquals(TrackCause.RESUME, cause())
        assertTrue(t.writes.filter { it.kind == "track" }.all { it.has("cause") })
    }

    @Test fun aRoutedJumpToASongNotInThisListReadsTheQueueFirst() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        val x = HolderExecutor(s, p)
        s.start("q_1", lease, index = 0); runCurrent()
        val reads = t.reads
        x.handle(QueueCommand("c_1", "q_1", QueueCommand.JUMP, version = null, index = 2, songId = "so_2"), null); runCurrent()
        assertEquals("the song is where this list has it: no read", reads, t.reads)
        x.handle(QueueCommand("c_2", "q_1", QueueCommand.JUMP, version = null, index = 0), null); runCurrent()
        assertEquals("no songId: no read", reads, t.reads)
        // Play Next on another device, then a jump to it before this phone read the edit (§7.9.8).
        t.queueItems = listOf("so_0", "so_new", "so_1", "so_2")
        x.handle(QueueCommand("c_3", "q_1", QueueCommand.JUMP, version = null, index = 1, songId = "so_new"), null); runCurrent()
        assertEquals("the queue is read first", reads + 1, t.reads)
        assertEquals("and adopted before the jump", 1, p.adopted)
        assertEquals(1, p.state.value.index)
        val write = t.writes.last()
        assertEquals("the song Segno has there", JsonPrimitive("so_new"), write.body["songId"])
        assertEquals(TrackCause.JUMP, (write.body["cause"] as JsonPrimitive).content)
        assertEquals("c_3", write.commandId)
    }

    @Test fun aRoutedJumpWhoseQueueReadFailsIsAnsweredUnreachableAndNothingMoves() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        val x = HolderExecutor(s, p)
        s.start("q_1", lease, index = 0); runCurrent()
        t.queueItems = listOf("so_0", "so_new", "so_1", "so_2")
        t.queueDelayMs = { 60_000 }
        x.handle(QueueCommand("c_1", "q_1", QueueCommand.JUMP, version = null, index = 1, songId = "so_new"), null)
        runCurrent()
        assertEquals("the read ends with the command (§7.9.8)", 0, p.state.value.index)
        val write = t.writes.last()
        assertEquals("c_1", write.commandId); assertEquals("unreachable", write.error)
        assertEquals("nothing adopted", 0, p.adopted)
    }

    @Test fun aRoutedJumpPausedDuringItsQueueReadIsLeftToSegno() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        val x = HolderExecutor(s, p)
        s.start("q_1", lease, index = 0); runCurrent()
        t.queueItems = listOf("so_0", "so_new", "so_1", "so_2")
        t.queueDelayMs = { 1_000 }
        val job = backgroundScope.launch { x.handle(QueueCommand("c_1", "q_1", QueueCommand.JUMP, version = null, index = 1, songId = "so_new"), null) }
        runCurrent()
        p.pause(); runCurrent()
        advanceTimeBy(2_000); runCurrent()
        assertTrue(job.isCompleted)
        assertEquals("the paused player does not move", 0, p.state.value.index)
        advanceTimeBy(10_000); runCurrent()
        assertTrue("no write confirms the jump", t.writes.none { it.commandId == "c_1" })
    }

    @Test fun itemsIsANoticeNothingIsWrittenToAnswerIt() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        val n = t.writes.size
        HolderExecutor(s, p).handle(QueueCommand("c_i", "q_1", QueueCommand.ITEMS, version = 20), null); runCurrent()
        advanceTimeBy(1_000); runCurrent()
        assertEquals("§7.9.9: no heartbeat or write with Segno-Command for items", n, t.writes.size)
        assertTrue(t.writes.none { it.commandId == "c_i" })
    }

    @Test fun aRoutedStartWaitsForAudioWithinSegnosResultTimeout() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        var waited = 0L
        val player = object : HolderPlayer by p {
            override suspend fun awaitAudio(timeoutMs: Long): Boolean { waited = timeoutMs; return true }
        }
        val s = HolderSession(backgroundScope, player, t, resultTimeoutMs = { 9_000 }, nowMs = { currentTime }).also { runCurrent() }
        s.start("q_1", lease, commandId = "c_1"); runCurrent()
        assertEquals("the answer goes back inside Segno's published wait", 7_000L, waited)
    }

    /** §7.9.8, §7.9.9: a routed start's audio wait ends with the command's `expiresAt`, counted from its arrival. */
    @Test fun aRoutedStartsAudioWaitCountsFromTheCommandsArrival() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        var waited = 0L
        val player = object : HolderPlayer by p {
            override suspend fun awaitAudio(timeoutMs: Long): Boolean { waited = timeoutMs; return true }
        }
        val s = HolderSession(backgroundScope, player, t, nowMs = { currentTime }).also { runCurrent() }
        t.queueDelayMs = { 1_500 }
        HolderExecutor(s, player).handle(QueueCommand("c_l", "q_1", QueueCommand.LOAD, version = null, index = 0, lease = lease,
            expiresAtMs = 105_000), serverTimeMs = 100_000)
        assertEquals("5 s to expiresAt, 1.5 s of it spent reading the queue", 3_500L, waited)
        HolderExecutor(s, player).handle(QueueCommand("c_m", "q_1", QueueCommand.LOAD, version = null, index = 0, lease = lease,
            expiresAtMs = 100_500), serverTimeMs = 100_000)
        assertEquals("a read that used up the time leaves no late start", 3_500L, waited)
        assertEquals("unreachable", t.writes.last().error)
    }

    /** §7.9.4: while paused here Segno applies moves itself; one routed during the paused write leaves the player alone. */
    @Test fun pausedHereRoutedMovesLeaveThePlayerAlone() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        val x = HolderExecutor(s, p)
        s.start("q_1", lease); runCurrent()
        t.answerDelayMs = 1_000
        p.pause(); runCurrent()
        val n = t.writes.size
        x.handle(QueueCommand("c_n", "q_1", QueueCommand.NEXT, version = null), null)
        x.handle(QueueCommand("c_s", "q_1", QueueCommand.SEEK, version = null, positionMs = 9_000), null); runCurrent()
        assertEquals("the player stays on its item", 0, p.state.value.index)
        assertEquals(0L, p.state.value.seeks)
        advanceTimeBy(2_000); runCurrent()
        assertEquals("nothing but the paused write", n, t.writes.size)
    }

    /** §7.9.4: a paused write without an answer is sent again until Segno answers; Play waits for that answer. */
    @Test fun aPausedWriteWithoutAnAnswerIsSentAgainAndPlayWaitsForIt() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 2
        p.pause(); runCurrent()
        assertTrue("the lease may still be Segno's", s.hasLease)
        var settled = false
        launch { s.awaitPauseAnswered(); settled = true }; runCurrent()
        advanceTimeBy(2_100); runCurrent()
        assertFalse("the first retry found no answer either", settled)
        advanceTimeBy(5_100); runCurrent()
        assertTrue("the second retry was answered", settled)
        assertFalse(s.hasLease)
        val paused = t.writes.takeLast(3).map { it.body["state"] }
        assertEquals("the pause and its two retries", List(3) { JsonPrimitive("paused") }, paused)
    }

    /** §7.9.4: the connection back sends an unanswered pause at once; an answered one leaves nothing to send. */
    @Test fun theConnectionBackSendsAnUnansweredPauseAtOnce() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 1
        p.pause(); runCurrent()
        val n = t.writes.size
        s.connectionBack("validated"); runCurrent()
        assertEquals(n + 1, t.writes.size); assertEquals(JsonPrimitive("paused"), t.writes.last().body["state"])
        assertFalse(s.hasLease)
        s.connectionBack("validated"); runCurrent()
        advanceTimeBy(60_000); runCurrent()
        assertEquals("answered: nothing more", n + 1, t.writes.size)
    }

    /** BP-LEASE-01: a paused write never answered stops being sent once its lease must have run out. */
    @Test fun anUnansweredPauseStopsWithItsLease() = runTest {
        val p = FakePlayer(); val t = FakeTransport()
        val s = session(p, t)
        s.start("q_1", lease); runCurrent()
        t.failNext = 1_000
        p.pause(); runCurrent()
        advanceTimeBy(120_000); runCurrent()
        assertFalse("the lease ran out", s.hasLease)
        val n = t.writes.size
        advanceTimeBy(60_000); runCurrent()
        assertEquals("no more retries", n, t.writes.size)
        assertTrue("the paused queue stays here", s.holding)
    }
}
