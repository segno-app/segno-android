package io.github.segno_app.core.connect

import io.github.segno_app.core.queues.QueueWithSongs
import io.github.segno_app.core.segno.SegnoClient
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.junit.Assert.*
import org.junit.Test

/** Segno Connect v2 core tests: frames, reducer, commands, link, and group moves. */
class ConnectCoreTest {
    private val liveFrame = """{"id": "42", "type": "live.updated", "serverTime": "2026-11-23T17:40:03.201Z",
        "data": {"liveRevision": 42, "serverTime": "2026-11-23T17:40:03.201Z", "live": {
            "liveRevision": 42, "serverTime": "2026-11-23T17:40:03.201Z",
            "queue": {"id": "q_1", "name": "Kind of Blue", "itemsVersion": 7,
                "entries": [
                    {"entryId": "e_0", "songId": "so_1", "albumId": "al_1", "durationMs": 562000},
                    {"entryId": "e_1", "songId": "so_2", "albumId": "al_1", "durationMs": 300000}
                ],
                "playback": {"entryId": "e_0", "songId": "so_1", "index": 0, "positionMs": 61000, "playInstanceId": "pi_1"},
                "itemCount": 2, "positionMsAt": 64200, "state": "playing", "station": null, "version": 7, "shuffle": false, "repeat": "off",
                "now": {"songId": "so_1", "title": "So What", "artistName": "Miles Davis", "albumId": "al_1", "albumName": "Kind of Blue",
                  "cover": {"id": "cv_1"}, "durationMs": 562000, "albumRating": 4}},
            "activePlayer": {"deviceId": "d_mac", "deviceName": "Mac", "expiresAt": "2026-11-23T17:41:13.000Z", "activationKind": "play"},
            "devices": [{"deviceId": "d_phone", "deviceName": "Pixel", "platform": "android", "online": true, "isHolder": false, "canPlay": true},
                        {"deviceId": "d_mac", "deviceName": "Mac", "platform": "macos", "online": true, "isHolder": true, "canPlay": true}],
            "playTarget": {"deviceId": "d_mac", "deviceName": "Mac", "reason": "lastPlayer"}}}}"""

    private fun live(): LiveSnapshot = (ConnectFrames.parse(liveFrame).second as ConnectEvent.Live).snapshot

    @Test fun liveUpdatedParsesConnectV2Envelope() {
        val (id, event) = ConnectFrames.parse(liveFrame)
        assertEquals("42", id)
        val live = (event as ConnectEvent.Live).snapshot
        assertEquals(42L, live.liveRevision)
        assertEquals("q_1", live.queue?.id)
        assertEquals(listOf("so_1", "so_2"), live.queue?.resolvedItems)
        assertEquals(listOf("al_1", "al_1"), live.queue?.resolvedAlbumIds)
        assertEquals(64200L, live.queue?.positionMsAt)
        assertEquals("Mac", live.activePlayer?.deviceName)
        assertEquals("So What", live.queue?.now?.title)
        assertEquals(2, live.devices.size)
        assertFalse(live.playTarget!!.here)
        assertEquals(java.time.Instant.parse("2026-11-23T17:40:03.201Z").toEpochMilli(), event.serverTimeMs)
    }

    @Test fun userdataAndUnknownFrames() {
        val u = ConnectFrames.parse("""{"id":"43","type": "userdata.updated", "data": {"kind": "album", "id": "al_1", "rating": 5,
            "updatedBy": {"deviceId": "d_mac", "deviceName": "Mac"}}}""").second as ConnectEvent.Userdata
        assertEquals(5, u.update.rating)
        assertNull(u.update.lastStartedAt)
        val started = (ConnectFrames.parse("""{"type": "userdata.updated", "data": {"kind": "album", "id": "al_1", "rating": 5,
            "lastStartedAt": "2026-12-03T21:04:11.000Z", "updatedBy": null}}""").second as ConnectEvent.Userdata).update
        assertEquals("2026-12-03T21:04:11.000Z", started.lastStartedAt)
        assertNull(started.playCount)
        assertNull(started.by)
        assertEquals(ConnectEvent.Ignored, ConnectFrames.parse("""{"type": "unknown.event", "data": {}}""").second)
        assertEquals(ConnectEvent.Ignored, ConnectFrames.parse("not json").second)
    }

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
    }

    @Test fun thePlayingAlbumIsSegnosNowPlayingAlbum() {
        val view = LiveStore.reduce(LiveState(), LiveInput.Updated(live(), receivedAtMs = 0))
        assertNull(view.playingAlbumId)
        val playing = LiveStore.reduce(LiveState(), LiveInput.Updated(live().copy(nowPlayingAlbumId = "al_9"), receivedAtMs = 0))
        assertEquals("al_9", playing.playingAlbumId)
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
        assertTrue(s.holder("d_mac"))
        s = LiveStore.reduce(s, LiveInput.Dropped)
        assertEquals(67_200L, s.positionAt(4_000))
        s = LiveStore.reduce(s, LiveInput.ContactLost(lastContactAtMs = 2_000))
        assertTrue(s.stale)
        assertEquals(65_200L, s.positionAt(10_000))
        s = LiveStore.reduce(s, LiveInput.Updated(live(), receivedAtMs = 20_000))
        assertFalse(s.stale)
    }

    @Test fun pausedQueueDoesNotAdvanceAndRatingsPatchNow() {
        val paused = live().let { it.copy(activePlayer = null, queue = it.queue!!.copy(state = "paused", positionMsAt = 5_000)) }
        var s = LiveStore.reduce(LiveState(), LiveInput.Updated(paused, 0))
        assertEquals(5_000L, s.positionAt(60_000))
        s = LiveStore.reduce(s, LiveInput.Userdata(UserdataUpdate("album", "al_1", 2)))
        assertEquals(2, s.queue?.now?.albumRating)
        val other = LiveStore.reduce(s, LiveInput.Userdata(UserdataUpdate("album", "al_9", 5)))
        assertSame(s, other)
    }

    @Test fun persistedViewComesBackFrozenAndCatchingUp() {
        var saved: String? = null
        val store = LiveStore(persist = { saved = it })
        store.apply(LiveInput.Updated(live(), 1_000))
        val back = LiveStore.restore(saved)
        assertTrue(back.catchingUp)
        assertEquals("q_1", back.queue?.id)
        assertEquals(64_200L, back.positionAt(99_000))
        assertEquals(LiveState(), LiveStore.restore("garbage"))
    }

    private class Fake(val status: Int, val body: String) : ConnectTransport {
        var sent: JsonObject? = null; var path: List<String> = emptyList()
        override suspend fun get(vararg segments: String) = SegnoClient.ConnectAnswer(status, body, null)
        override suspend fun post(bodyJson: String, vararg segments: String, once: Boolean): SegnoClient.ConnectAnswer {
            sent = Json.parseToJsonElement(bodyJson) as JsonObject
            path = segments.toList()
            return SegnoClient.ConnectAnswer(status, this.body, null)
        }
        override suspend fun patch(bodyJson: String, vararg segments: String) = SegnoClient.ConnectAnswer(status, this.body, null)
        override suspend fun queueWithSongs(queueId: String) = SegnoClient.ConnectAnswer(status, this.body, null) to null
        override suspend fun plays(bodyJson: String) = SegnoClient.ConnectAnswer(status, this.body, null)
    }

    @Test fun playHereAndUnifiedCommandsHitLiveCommand() = runTest {
        val fake = Fake(200, """{"live":{"liveRevision":43,"serverTime":"2026-11-23T17:40:04.000Z","queue":{"id":"q_1","entries":[{"entryId":"e_0","songId":"so_1","albumId":"al_1"}],"positionMsAt":1200,"version":3},"activePlayer":{"deviceId":"d_phone","deviceName":"Phone","expiresAt":"2026-11-23T17:41:14.000Z","activationKind":"play"},"devices":[]}}""")
        val o = LiveCommands(fake).play(here = true)
        assertEquals(true, (fake.sent!!["targetHere"] as JsonPrimitive).booleanOrNull)
        assertEquals("play", (fake.sent!!["action"] as JsonPrimitive).content)
        assertEquals(listOf("live", "command"), fake.path)
        o as Outcome.Applied
        assertEquals("d_phone", o.live?.activePlayer?.deviceId)
        assertEquals(1200L, o.queue?.positionMsAt)
    }

    @Test fun unifiedEditsAndTransferGoToLiveCommand() = runTest {
        val fake = Fake(200, """{"liveRevision":44}""")
        val cmds = LiveCommands(fake)
        assertTrue(cmds.moveEntries(listOf("e_4", "e_5"), 0, 7) is Outcome.Applied)
        assertEquals(listOf("live", "command"), fake.path)
        assertEquals(Json.parseToJsonElement("""{"action":"edit_move","entryIds":["e_4","e_5"],"toIndex":0,"baseItemsVersion":7}"""), fake.sent)

        assertTrue(cmds.removeEntries(listOf("e_1")) is Outcome.Applied)
        assertEquals(Json.parseToJsonElement("""{"action":"edit_remove","entryIds":["e_1"]}"""), fake.sent)

        assertTrue(cmds.transfer("d_mac") is Outcome.Applied)
        assertEquals(Json.parseToJsonElement("""{"action":"transfer","toDeviceId":"d_mac"}"""), fake.sent)
    }

    @Test fun noAnswerIsStatusZero() = runTest {
        val down = object : ConnectTransport {
            override suspend fun get(vararg segments: String): SegnoClient.ConnectAnswer = throw java.io.IOException()
            override suspend fun post(bodyJson: String, vararg segments: String, once: Boolean): SegnoClient.ConnectAnswer = throw java.io.IOException()
            override suspend fun patch(bodyJson: String, vararg segments: String): SegnoClient.ConnectAnswer = throw java.io.IOException()
            override suspend fun queueWithSongs(queueId: String): Pair<SegnoClient.ConnectAnswer, QueueWithSongs?> = throw java.io.IOException()
            override suspend fun plays(bodyJson: String): SegnoClient.ConnectAnswer = throw java.io.IOException()
        }
        assertEquals(0, (LiveCommands(down).play() as Outcome.Failed).status)
        assertNull(LiveCommands(down).live())
    }

    @Test fun aResetWhileWantedOpensTheSocketAgain() = runTest {
        var opens = 0
        val sink = object : ConnectSink {
            override fun opened() {}
            override fun dropped(explicitQuit: Boolean) {}
            override fun contactLost(lastContactAtMs: Long) {}
            override fun event(event: ConnectEvent) {}
        }
        val link = ConnectLink(backgroundScope, { 0L }, open = { _, _, _ -> opens++; null }, ensureServer = {}, sink = sink)
        link.setWanted(true); testScheduler.runCurrent()
        assertEquals(1, opens)
        link.reset(); testScheduler.runCurrent()
        assertEquals(2, opens)
        link.setWanted(false); link.reset(); testScheduler.runCurrent()
        assertEquals(2, opens)
    }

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
            override fun dropped(explicitQuit: Boolean) {}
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
        assertEquals(listOf(1000 to null, 1000 to null, 1000 to null), closes)
        closes.clear()
        link.quit()
        assertEquals(listOf(ConnectLink.QUIT_CODE to "quit"), closes)
        val before = opens
        listener!!.onClosed(socket, 4000, "quit"); open()
        testScheduler.advanceTimeBy(ConnectLink.MAX_BACKOFF_MS * 2); open()
        assertEquals(before, opens)
        link.setWanted(true); open()
        assertEquals(before + 1, opens)
    }

    @Test fun anAlbumDragIsOneGroupMove() {
        val q = listOf("a", "b", "c", "d", "e", "f")
        assertEquals(LiveMoves.Group(listOf(0, 1), 2, listOf("a", "b")), LiveMoves.group(q, from = 0, count = 2, target = 2))
        assertEquals(LiveMoves.Group(listOf(3, 4, 5), 0, listOf("d", "e", "f")), LiveMoves.group(q, from = 3, count = 3, target = 0))
        assertNull(LiveMoves.group(q, 1, 2, 1))
        assertNull(LiveMoves.group(q, 5, 2, 0))
        assertNull(LiveMoves.group(q, 0, 2, 5))
        val map = listOf(0, 2, 3, 4)
        assertEquals(Triple(3, 2, 0), LiveMoves.serverBlock(2, 4, 0, 4, 5) { map.getOrNull(it) })
        assertEquals(Triple(0, 3, 2), LiveMoves.serverBlock(0, 2, 2, 4, 5) { map.getOrNull(it) })
        assertEquals(Triple(0, 2, 2), LiveMoves.serverBlock(0, 2, 2, 6, 6) { it })
    }

    @Test fun aContinueLoadCarriesItsStartPosition() = runTest {
        val fake = Fake(200, """{"liveRevision":44}""")
        LiveCommands(fake).loadSongs(listOf("so_1", "so_2", "so_3"), 2, "Album", positionMs = 69_000)
        val sent = fake.sent!!
        assertEquals("2", (sent["index"] as JsonPrimitive).content)
        assertEquals("69000", (sent["positionMs"] as JsonPrimitive).content)
        LiveCommands(fake).loadSongs(listOf("so_1"), 0, "Album")
        assertNull(fake.sent!!["positionMs"])
    }

    @Test fun aLoadWithoutSongsIsNotSentAndEmptyQueueRefused() = runTest {
        val fake = Fake(200, """{"liveRevision":44}""")
        val o = LiveCommands(fake).loadSongs(emptyList())
        assertNull(fake.sent)
        assertEquals("empty_queue", (o as Outcome.Failed).code)
        assertFalse(playsLocallyWithoutAnswer(o))
        val segno = LiveCommands(Fake(400, """{"code": "empty_queue"}""")).loadPlaylist("pl_empty")
        assertEquals("empty_queue", (segno as Outcome.Failed).code)
    }
}
