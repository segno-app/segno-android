package io.github.segno_app.core.connect

import io.github.segno_app.core.segno.SegnoClient
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

/** Segno Connect core: frames from the contract's examples (spec §2.3, §2.5, §2.8–§2.10), the reducer, the answers. */
class ConnectCoreTest {
    private val liveFrame = """{"id": 42, "type": "live.updated", "at": "2026-11-23T17:40:03.200Z", "serverTime": "2026-11-23T17:40:03.201Z",
        "data": {"liveQueueId": "q_1", "queue": {"id": "q_1", "name": "Kind of Blue", "items": ["so_1", "so_2"], "albumIds": ["al_1", "al_1"],
        "itemCount": 2, "currentIndex": 0, "positionMs": 61000, "positionAt": "2026-11-23T17:40:00.000Z", "positionMsAt": 64200,
        "state": "playing", "station": null, "version": 7, "shuffle": false, "repeat": "off",
        "lease": {"leaseId": null, "deviceId": "d_mac", "deviceName": "Mac", "grantedAt": "x", "expiresAt": "y"},
        "now": {"songId": "so_1", "title": "So What", "artistName": "Miles Davis", "albumId": "al_1", "albumName": "Kind of Blue",
          "cover": {"id": "cv_1", "etag": "e", "sizes": [192]}, "durationMs": 562000, "albumRating": 4, "albumStarredAt": null,
          "songRating": 0, "songStarredAt": null}},
        "devices": [{"deviceId": "d_phone", "deviceName": "Pixel", "platform": "android", "online": true, "isHolder": false},
                    {"deviceId": "d_mac", "deviceName": "Mac", "platform": "macos", "online": true, "isHolder": true}],
        "playTarget": {"deviceId": "d_mac", "deviceName": "Mac", "reason": "lastPlayer"}, "resumeWindowEndsAt": null}}"""

    private fun live(): LiveSnapshot = (ConnectFrames.parse(liveFrame).second as ConnectEvent.Live).snapshot

    @Test fun liveUpdatedParsesTheWholeView() {
        val (id, event) = ConnectFrames.parse(liveFrame)
        assertEquals(42L, id)
        val live = (event as ConnectEvent.Live).snapshot
        assertEquals("q_1", live.liveQueueId)
        assertEquals(listOf("al_1", "al_1"), live.queue?.albumIds)
        assertEquals(64200L, live.queue?.positionMsAt)
        assertEquals("Mac", live.queue?.lease?.deviceName)
        assertEquals("So What", live.queue?.now?.title)
        assertEquals(2, live.devices.size)
        assertFalse(live.playTarget!!.here)
        assertEquals(java.time.Instant.parse("2026-11-23T17:40:03.201Z").toEpochMilli(), event.serverTimeMs)
    }

    @Test fun queueCommandWithLeaseArgsAndExpiry() {
        val (_, event) = ConnectFrames.parse("""{"type": "queue.command", "serverTime": "2026-11-23T18:02:21.000Z", "data": {
            "commandId": "c_42", "queueId": "q_1", "action": "load", "version": 31, "args": {"index": 3, "positionMs": 0},
            "lease": {"leaseId": "ls_1", "deviceId": "d_phone", "expiresAt": "z", "renewMs": 30000}, "playback": null,
            "from": {"deviceId": "d_mac", "deviceName": "Mac"}, "expiresAt": "2026-11-23T18:02:20.000Z"}}""")
        val c = event as ConnectEvent.Command
        assertEquals("load", c.command.action)
        assertEquals(3, c.command.index)
        assertEquals(31L, c.command.version)
        assertEquals("ls_1", c.command.lease?.leaseId)
        assertEquals(30000L, c.command.lease?.renewMs)
        assertEquals("Mac", c.command.from?.deviceName)
        assertTrue("expiresAt before serverTime: a replay", c.command.expired(c.serverTimeMs))
    }

    /** A takeover names its place; a lease that cannot be read costs only the lease, not the command. */
    @Test fun takeoverPlaybackAndAnUnreadableLease() {
        val c = (ConnectFrames.parse("""{"type": "queue.command", "data": {"commandId": "c_7", "action": "takeover",
            "args": {"reason": "user"}, "lease": "soon", "playback": {"currentIndex": 4, "songId": "so_9", "positionMs": 1200}}}""")
            .second as ConnectEvent.Command).command
        assertEquals(QueueCommand.Playback(4, "so_9", 1200L), c.playback)
        assertEquals("user", c.reason)
        assertNull(c.lease)
        assertNull(c.queueId)
        assertEquals(ConnectEvent.Ignored, ConnectFrames.parse("""{"type": "queue.command", "data": {"action": "load"}}""").second)
    }

    @Test fun commandResultsAndUserdata() {
        val done = ConnectFrames.parse("""{"type": "command.done", "data": {"commandId": "c_1", "by": {"deviceId": "d_mac"}}}""").second
        assertEquals(CommandResult("c_1", true, null, io.github.segno_app.core.queues.DeviceRef("d_mac", null)), (done as ConnectEvent.Result).result)
        val failed = ConnectFrames.parse("""{"type": "command.failed", "data": {"commandId": "c_2", "reason": "no_answer"}}""").second
        assertEquals("no_answer", (failed as ConnectEvent.Result).result.reason)
        val u = ConnectFrames.parse("""{"type": "userdata.updated", "data": {"kind": "album", "id": "al_1", "rating": 5, "starredAt": null,
            "updatedBy": {"deviceId": "d_mac", "deviceName": "Mac"}}}""").second as ConnectEvent.Userdata
        assertEquals(5, u.update.rating)
        assertNull("a rating carries no start", u.update.lastStartedAt)
        // BP-CONN-28: an album start (Segno's publishStarted: no play count, updatedBy null).
        val started = (ConnectFrames.parse("""{"type": "userdata.updated", "data": {"kind": "album", "id": "al_1", "rating": 5,
            "starredAt": null, "lastStartedAt": "2026-12-03T21:04:11.000Z", "updatedBy": null}}""").second as ConnectEvent.Userdata).update
        assertEquals("2026-12-03T21:04:11.000Z", started.lastStartedAt)
        assertNull(started.playCount)
        assertNull(started.by)
        assertEquals(ConnectEvent.Ignored, ConnectFrames.parse("""{"type": "lease.granted", "data": {}}""").second)
        assertEquals(ConnectEvent.Ignored, ConnectFrames.parse("not json").second)
    }

    /** BP-CONN-28: `resume.updated` carries the full point; `resume.deleted` only the target; playlist points are ignored. */
    @Test fun resumeEventsCarryTheFullAlbumPoint() {
        val updated = ConnectFrames.parse("""{"type": "resume.updated", "data": {"kind": "album", "targetId": "al_7", "songId": "so_3",
            "index": 2, "positionMs": 61000, "songDurationMs": 240000, "heardMs": 300000, "updatedAt": "2026-12-03T21:04:11.000Z",
            "updatedBy": {"deviceId": "d_mac", "deviceName": "Mac", "kind": "laptop"}}}""").second as ConnectEvent.ResumeChanged
        assertEquals("al_7", updated.albumId)
        val p = updated.point!!
        assertEquals(listOf("so_3", "2", "61000", "240000", "2026-12-03T21:04:11.000Z"),
            listOf(p.songId, "${p.index}", "${p.positionMs}", "${p.songDurationMs}", p.updatedAt))
        val deleted = ConnectFrames.parse("""{"type": "resume.deleted", "data": {"kind": "album", "targetId": "al_7"}}""").second
        assertEquals(ConnectEvent.ResumeChanged("al_7", null), deleted)
        assertEquals(ConnectEvent.Ignored, ConnectFrames.parse("""{"type": "resume.updated", "data": {"kind": "playlist", "targetId": "pl_1",
            "songId": "so_1", "index": 0}}""").second)
        assertEquals("a point without its song is unreadable", ConnectEvent.Ignored,
            ConnectFrames.parse("""{"type": "resume.updated", "data": {"kind": "album", "targetId": "al_7"}}""").second)
    }

    /** BP-CONN-28: Home's playing marker is Segno's `nowPlayingAlbumId` (§7.9.3); the app keeps no rule of its own. */
    @Test fun thePlayingAlbumIsSegnosNowPlayingAlbum() {
        val view = LiveStore.reduce(LiveState(), LiveInput.Updated(live(), receivedAtMs = 0))
        assertNull("no nowPlayingAlbumId, nothing playing, whatever the queue's state", view.playingAlbumId)
        val playing = LiveStore.reduce(LiveState(), LiveInput.Updated(live().copy(nowPlayingAlbumId = "al_9"), receivedAtMs = 0))
        assertEquals("al_9", playing.playingAlbumId)
        assertEquals("paused inside the resume window Segno still names it", "al_9",
            playing.copy(snapshot = playing.snapshot!!.copy(queue = playing.queue!!.copy(state = "paused", lease = null))).playingAlbumId)
        assertEquals("al_9", LiveCommands.json.decodeFromString(LiveSnapshot.serializer(),
            """{"liveQueueId": null, "nowPlayingAlbumId": "al_9", "resumeWindowEndsAt": "2026-11-23T18:10:00.000Z"}""").nowPlayingAlbumId)
        // A restored view catching up, or one whose contact is lost, marks nothing.
        assertNull(LiveStore.restore(LiveStore.encode(playing)).playingAlbumId)
        assertNull(LiveStore.reduce(playing, LiveInput.ContactLost(lastContactAtMs = 0)).playingAlbumId)
    }

    @Test fun reducerAnchorsTicksAndStopsOnLostContact() {
        var s = LiveStore.reduce(LiveState(), LiveInput.Opened)
        assertTrue(s.catchingUp)
        s = LiveStore.reduce(s, LiveInput.Updated(live(), receivedAtMs = 1_000))
        assertFalse(s.catchingUp)
        assertEquals(64_200L, s.positionAt(1_000))
        assertEquals(66_200L, s.positionAt(3_000))
        assertTrue(s.playingElsewhere("d_phone"))
        assertFalse(s.holder("d_phone"))
        s = LiveStore.reduce(s, LiveInput.Dropped)
        assertEquals("a drop alone is not lost contact", 67_200L, s.positionAt(4_000))
        s = LiveStore.reduce(s, LiveInput.ContactLost(lastContactAtMs = 2_000))
        assertTrue(s.stale)
        assertEquals("time stops at the last contact", 65_200L, s.positionAt(10_000))
        s = LiveStore.reduce(s, LiveInput.Updated(live(), receivedAtMs = 20_000))
        assertFalse(s.stale)
    }

    @Test fun pausedQueueDoesNotAdvanceAndRatingsPatchNow() {
        val paused = live().let { it.copy(queue = it.queue!!.copy(state = "paused", positionMsAt = 5_000)) }
        var s = LiveStore.reduce(LiveState(), LiveInput.Updated(paused, 0))
        assertEquals(5_000L, s.positionAt(60_000))
        s = LiveStore.reduce(s, LiveInput.Userdata(UserdataUpdate("album", "al_1", 2, null, null)))
        assertEquals(2, s.queue?.now?.albumRating)
        val other = LiveStore.reduce(s, LiveInput.Userdata(UserdataUpdate("album", "al_9", 5, null, null)))
        assertSame(s, other)
    }

    @Test fun persistedViewComesBackFrozenAndCatchingUp() {
        var saved: String? = null
        val store = LiveStore(persist = { saved = it })
        store.apply(LiveInput.Updated(live(), 1_000))
        val back = LiveStore.restore(saved)
        assertTrue(back.catchingUp)
        assertEquals("q_1", back.queue?.id)
        assertEquals("frozen at the last place until the first live.updated", 64_200L, back.positionAt(99_000))
        assertEquals(LiveState(), LiveStore.restore("garbage"))
    }

    @Test fun failedResultIsShownUntilDone() {
        var s = LiveStore.reduce(LiveState(), LiveInput.Result(CommandResult("c_1", false, "no_answer", null)))
        assertEquals("no_answer", s.failed?.reason)
        s = LiveStore.reduce(s, LiveInput.Result(CommandResult("c_1", true, null, null)))
        assertNull(s.failed)
    }

    // ---- answers ----

    private class Fake(val status: Int, val body: String) : ConnectTransport {
        var sent: JsonObject? = null; var path: List<String> = emptyList()
        override suspend fun get(vararg segments: String) = SegnoClient.ConnectAnswer(status, body, null)
        override suspend fun post(body: JsonObject, vararg segments: String, once: Boolean): SegnoClient.ConnectAnswer {
            sent = body; path = segments.toList(); return SegnoClient.ConnectAnswer(status, this.body, null)
        }
    }

    @Test fun playHereCarriesLeaseAndQueue() = runTest {
        val fake = Fake(202, """{"commandId": "c", "queueId": "q_1", "outcome": "play_here", "target": {"deviceId": "d_phone"},
            "lease": {"leaseId": "ls_9", "deviceId": "d_phone", "expiresAt": "x", "renewMs": 30000},
            "queue": {"id": "q_1", "items": ["so_1"], "albumIds": ["al_1"], "version": 3, "positionMsAt": 1200}}""")
        val o = LiveCommands(fake, newId = { "c" }).play(here = true)
        assertEquals("here", (fake.sent!!["target"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals(listOf("live", "command"), fake.path)
        o as Outcome.PlayHere
        assertEquals("ls_9", o.lease.leaseId)
        assertEquals(1200L, o.queue.positionMsAt)
    }

    @Test fun sentAppliedAndRefusals() = runTest {
        assertTrue(LiveCommands(Fake(202, """{"outcome": "sent", "target": {"deviceId": "d_mac", "deviceName": "Mac"}}""")).next() is Outcome.Sent)
        assertTrue(LiveCommands(Fake(202, """{"outcome": "applied", "queue": {"id": "q", "version": 2}}""")).pause() is Outcome.Applied)
        val locked = LiveCommands(Fake(409, """{"code": "station_locked"}""")).append(listOf("so_1"))
        assertEquals("station_locked", (locked as Outcome.Failed).code)
        val mismatch = LiveCommands(Fake(409, """{"code": "index_mismatch", "currentKind": "queue", "current": {"id": "q", "items": ["a"], "version": 9}}"""))
            .remove(listOf(1), listOf("so_x"))
        assertEquals(9L, (mismatch as Outcome.Failed).current?.version)
        val resume = LiveCommands(Fake(409, """{"code": "version_conflict", "currentKind": "resume", "current": {"id": "r", "version": 1}}""")).play()
        assertNull("a resume point's conflict is never taken as a queue", (resume as Outcome.Failed).current)
        val bad = LiveCommands(Fake(202, """{"outcome": "play_here"}""")).play()
        assertEquals("play_here without a lease is refused", "bad_answer", (bad as Outcome.Failed).code)
    }

    @Test fun noAnswerIsStatusZero() = runTest {
        val down = object : ConnectTransport {
            override suspend fun get(vararg segments: String): SegnoClient.ConnectAnswer = throw java.io.IOException()
            override suspend fun post(body: JsonObject, vararg segments: String, once: Boolean): SegnoClient.ConnectAnswer = throw java.io.IOException()
        }
        assertEquals(0, (LiveCommands(down).play() as Outcome.Failed).status)
        assertNull(LiveCommands(down).live())
    }

    /**
     * The hand-over moment (Segno answers again on a reopened socket) is seen once per opening, also when the
     * collector never saw the catching-up state in between (StateFlow conflation, a cancelled collectLatest).
     */
    @Test fun eachReopeningGivesOneFreshViewEvenWhenItsCatchingUpStateWasMissed() {
        val fresh = FreshViews()
        var s = LiveStore.restore(null)
        assertFalse("restored: catching up", fresh.fresh(s))
        s = LiveStore.reduce(LiveStore.reduce(s, LiveInput.Opened), LiveInput.Updated(live(), 1_000))
        assertTrue(fresh.fresh(s))
        s = LiveStore.reduce(s, LiveInput.Updated(live(), 2_000))
        assertFalse("a plain update on the same connection", fresh.fresh(s))
        // Segno restarts: the socket drops and reopens; the collector only sees the state after the first live.updated.
        s = LiveStore.reduce(LiveStore.reduce(LiveStore.reduce(s, LiveInput.Dropped), LiveInput.Opened), LiveInput.Updated(live(), 3_000))
        assertTrue("the reopening is not missed", fresh.fresh(s))
        // Sign-out keeps the count, so the next account's first opening is new too.
        s = LiveStore.reduce(LiveStore.reduce(LiveStore.reduce(s, LiveInput.Reset), LiveInput.Opened), LiveInput.Updated(live(), 4_000))
        assertTrue(fresh.fresh(s))
    }

    /** A session replaced by another while the socket is wanted opens it again for the new one. */
    @Test fun aResetWhileWantedOpensTheSocketAgain() = runTest {
        var opens = 0
        val sink = object : ConnectSink {
            override fun opened() {}
            override fun dropped() {}
            override fun contactLost(lastContactAtMs: Long) {}
            override fun event(event: ConnectEvent) {}
        }
        val link = ConnectLink(backgroundScope, { 0L }, open = { _, _, _ -> opens++; null }, ensureServer = {}, sink = sink)
        link.setWanted(true); testScheduler.runCurrent()
        assertEquals(1, opens)
        link.reset(); testScheduler.runCurrent()
        assertEquals("Connected(1) → Connected(2): the new session's socket", 2, opens)
        link.setWanted(false); link.reset(); testScheduler.runCurrent()
        assertEquals("not wanted: stays closed", 2, opens)
    }

    /**
     * §7.9.16 step 9, §11.1: a quit closes the socket with 4000 "quit" (Segno shows the phone gone at once); going to
     * the background, a network change and another session close with 1000 (the reconnect grace stays).
     */
    @Test fun aQuitClosesWith4000OthersWith1000() = runTest {
        val closes = mutableListOf<Pair<Int, String?>>()
        val socket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://segno.test/api/v1/events").build()
            override fun queueSize() = 0L
            override fun send(text: String) = true
            override fun send(bytes: okio.ByteString) = true
            override fun close(code: Int, reason: String?): Boolean { closes += code to reason; return true }
            override fun cancel() {}
        }
        val sink = object : ConnectSink {
            override fun opened() {}
            override fun dropped() {}
            override fun contactLost(lastContactAtMs: Long) {}
            override fun event(event: ConnectEvent) {}
        }
        var opens = 0
        var listener: okhttp3.WebSocketListener? = null
        val link = ConnectLink(backgroundScope, { 0L }, open = { _, _, l -> opens++; listener = l; socket }, ensureServer = {}, sink = sink)
        fun open() { testScheduler.runCurrent() }
        link.setWanted(true); open()
        link.setWanted(false)
        link.setWanted(true); open()
        link.networkChanged(); open()
        link.reset(); open()
        assertEquals("background, network change, another session", listOf(1000 to null, 1000 to null, 1000 to null), closes)
        closes.clear()
        link.quit()
        assertEquals(listOf(ConnectLink.QUIT_CODE to "quit"), closes)
        // Segno answers the close: no reconnect follows.
        val before = opens
        listener!!.onClosed(socket, 4000, "quit"); open()
        testScheduler.advanceTimeBy(ConnectLink.MAX_BACKOFF_MS * 2); open()
        assertEquals("after a quit nothing opens by itself", before, opens)
        link.setWanted(true); open()
        assertEquals("in front again: open", before + 1, opens)
    }

    /** BP-CONN-24 (§7.9.6 group move): an album drag under Connect is one `move` with `indices`, the block's first at `at`. */
    @Test fun anAlbumDragIsOneGroupMove() {
        val q = listOf("a", "b", "c", "d", "e", "f")
        // Down: album (a, b) to after d (Media3 newIndex 2 in the result).
        assertEquals(LiveMoves.Group(listOf(0, 1), 2, listOf("a", "b")), LiveMoves.group(q, from = 0, count = 2, target = 2))
        // Up: album (d, e, f) to the top.
        assertEquals(LiveMoves.Group(listOf(3, 4, 5), 0, listOf("d", "e", "f")), LiveMoves.group(q, from = 3, count = 3, target = 0))
        assertNull("no move", LiveMoves.group(q, 1, 2, 1))
        assertNull("out of range", LiveMoves.group(q, 5, 2, 0))
        assertNull("`at` past itemCount − count", LiveMoves.group(q, 0, 2, 5))
        // The holder left Segno's index 1 out (a missing song): shown 0..3 are Segno 0, 2, 3, 4.
        val map = listOf(0, 2, 3, 4)
        assertEquals("shown (2,3) to the top: Segno 3..4 to 0", Triple(3, 2, 0), LiveMoves.serverBlock(2, 4, 0, 4, 5) { map.getOrNull(it) })
        assertEquals("shown (0,1) to the end", Triple(0, 3, 2), LiveMoves.serverBlock(0, 2, 2, 4, 5) { map.getOrNull(it) })
        assertEquals("a viewer: the same indices", Triple(0, 2, 2), LiveMoves.serverBlock(0, 2, 2, 6, 6) { it })
    }

    /** §7.9.6's example on the wire: `{op: move, indices, at, songIds}` to `/live/edit`, no `from` or `songId`, one request. */
    @Test fun aGroupMoveIsOneEditWithIndicesAtAndTheirSongs() = runTest {
        var posts = 0
        val fake = object : ConnectTransport {
            var sent: JsonObject? = null; var path: List<String> = emptyList()
            override suspend fun get(vararg segments: String) = SegnoClient.ConnectAnswer(200, "{}", null)
            override suspend fun post(body: JsonObject, vararg segments: String, once: Boolean): SegnoClient.ConnectAnswer {
                posts++; sent = body; path = segments.toList()
                return SegnoClient.ConnectAnswer(200, """{"outcome": "applied", "queue": {"id": "q", "version": 4}}""", null)
            }
        }
        // The drag of shown rows 4..5 (an album) to the top of a six-row queue, as ConnectPlayback reads it.
        val items = listOf("so_1", "so_2", "so_3", "so_4", "so_5", "so_6")
        val (from, count, target) = LiveMoves.serverBlock(4, 6, 0, 6, 6) { it }!!
        val g = LiveMoves.group(items, from, count, target)!!
        val o = LiveCommands(fake, newId = { "c_move" }).moveGroup(g.indices, g.at, g.songIds)
        assertTrue(o is Outcome.Applied)
        assertEquals("one request for the whole album", 1, posts)
        assertEquals(listOf("live", "edit"), fake.path)
        assertEquals(kotlinx.serialization.json.Json.parseToJsonElement(
            """{"op": "move", "indices": [4, 5], "at": 0, "songIds": ["so_5", "so_6"], "commandId": "c_move"}"""), fake.sent)
    }

    // ---- Segno 0.28.0 (§7.9.3, §7.9.8, §7.9.12) ----

    @Test fun v028_liveViewCarriesLastPlayerStateSinceAndEndOfQueue() {
        val frame = liveFrame.replace(""""resumeWindowEndsAt": null}}""", """"resumeWindowEndsAt": null,
            "lastPlayer": {"deviceId": "d_mac", "deviceName": "Mac", "platform": "macos", "kind": "laptop", "online": false,
              "state": "dropped", "since": "2026-11-26T11:02:10.000Z"},
            "endOfQueue": {"stationId": "liked", "name": "Liked"}}}""")
        val live = (ConnectFrames.parse(frame).second as ConnectEvent.Live).snapshot
        assertEquals(LastPlayer("d_mac", "Mac", "macos", "laptop", false, "dropped", "2026-11-26T11:02:10.000Z"), live.lastPlayer)
        assertEquals(LastPlayer.DROPPED, live.lastPlayer?.shownState)
        assertEquals(EndOfQueue("liked", "Liked"), live.endOfQueue)
        assertNull("absent: null", live().lastPlayer); assertNull(live().endOfQueue)
        val saved = LiveStore.encode(LiveState(snapshot = live))
        assertEquals("the persisted view keeps both", live, LiveStore.restore(saved).snapshot)
    }

    @Test fun v028_stopCarriesTheLeaseItTakesAway() {
        val c = ConnectFrames.parse("""{"type": "queue.command", "data": {"commandId": "c_9", "queueId": "q_1", "action": "stop",
            "args": {"reason": "new_queue", "leaseId": "ls_7"}}}""").second as ConnectEvent.Command
        assertEquals("new_queue", c.command.reason); assertEquals("ls_7", c.command.leaseId)
    }

    /** wide-layouts §2: Continue's `load` carries the saved point (§7.9 `positionMs?`); a plain Play does not. */
    @Test fun aContinueLoadCarriesItsStartPosition() = runTest {
        val fake = Fake(202, """{"outcome": "applied"}""")
        LiveCommands(fake).loadSongs(listOf("so_1", "so_2", "so_3"), 2, "Album", positionMs = 69_000)
        val sent = fake.sent!!
        assertEquals("2", (sent["index"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("69000", (sent["positionMs"] as kotlinx.serialization.json.JsonPrimitive).content)
        LiveCommands(fake).loadSongs(listOf("so_1"), 0, "Album")
        assertNull("no position: the key is left out", fake.sent!!["positionMs"])
    }

    @Test fun v028_aLoadWithoutSongsIsNotSentAndSegnosEmptyQueueIsARefusal() = runTest {
        val fake = Fake(202, """{"outcome": "applied"}""")
        val o = LiveCommands(fake).loadSongs(emptyList())
        assertNull("nothing sent", fake.sent)
        assertEquals("empty_queue", (o as Outcome.Failed).code); assertNull("not Segno's answer", o.commandId)
        assertFalse("a refusal, not the no-answer fallback", playsLocallyWithoutAnswer(o))
        val segno = LiveCommands(Fake(400, """{"code": "empty_queue"}"""), newId = { "c" }).loadPlaylist("pl_empty")
        assertEquals("empty_queue", (segno as Outcome.Failed).code); assertEquals("c", segno.commandId)
    }
}
