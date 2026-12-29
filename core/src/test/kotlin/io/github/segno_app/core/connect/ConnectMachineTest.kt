package io.github.segno_app.core.connect

import io.github.segno_app.core.model.Song
import io.github.segno_app.core.queues.QueueWithSongs
import io.github.segno_app.core.queues.SegnoPlaybackRef
import io.github.segno_app.core.queues.SegnoQueue
import io.github.segno_app.core.queues.SegnoQueueEntry
import io.github.segno_app.core.segno.SegnoClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * End-to-end integration tests exercising Kotlin [ConnectMachine] wired to the real compiled Rust
 * `segno-core-ffi` (`MachineHandle` with `FfiPolicy.Mobile`) via JNA.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectMachineTest {
    private class FakePlayer : HolderPlayer {
        private val _state = MutableStateFlow(HolderPlayerState())
        override val state: StateFlow<HolderPlayerState> = _state
        val calls = CopyOnWriteArrayList<String>()

        override fun install(queue: QueueWithSongs, index: Int, positionMs: Long, play: Boolean): Boolean {
            val songId = queue.queue.resolvedItems?.getOrNull(index) ?: return false
            calls.add("install:$songId@$positionMs:$play")
            _state.value = _state.value.copy(index = index, songId = songId, playing = play, positionMs = positionMs, finished = false)
            return true
        }

        override fun adopt(queue: QueueWithSongs): Boolean {
            calls.add("adopt:${queue.queue.itemsVersion}")
            return true
        }

        override fun play() { calls.add("play"); _state.value = _state.value.copy(playing = true) }
        override fun pause() { calls.add("pause"); _state.value = _state.value.copy(playing = false) }
        override fun stop() { calls.add("stop"); _state.value = _state.value.copy(playing = false, songId = null, index = null) }
        override fun seek(positionMs: Long) { calls.add("seek:$positionMs"); _state.value = _state.value.copy(positionMs = positionMs) }
        override fun jump(index: Int, positionMs: Long) { calls.add("jump:$index@$positionMs") }
        override fun next(): Boolean { calls.add("next"); return true }

        fun finishCurrentTrack() {
            val s = _state.value
            _state.value = s.copy(advances = s.advances + 1)
        }
    }

    private class FakeTransport : ConnectTransport {
        val posts = CopyOnWriteArrayList<Pair<String, String>>()
        val patches = CopyOnWriteArrayList<String>()
        val playsUploads = CopyOnWriteArrayList<String>()
        var liveBody: String = """{"liveRevision":1,"serverTime":"2026-12-22T04:00:00.000Z","queue":null,"activePlayer":null,"devices":[]}"""
        var onPost: suspend (String) -> SegnoClient.ConnectAnswer = {
            SegnoClient.ConnectAnswer(200, """{"liveRevision":2}""", null)
        }
        var onPatch: suspend (String) -> SegnoClient.ConnectAnswer = {
            SegnoClient.ConnectAnswer(200, """{"liveRevision":2,"itemsVersion":1,"serverTime":"2026-12-22T04:00:05.000Z","expiresAt":"2026-12-22T04:01:15.000Z"}""", null)
        }
        var onPlays: suspend (String) -> SegnoClient.ConnectAnswer = {
            SegnoClient.ConnectAnswer(200, """{"accepted":["pi_1"],"rejected":[]}""", null)
        }
        val queues = HashMap<String, Pair<String, QueueWithSongs>>()

        override suspend fun get(vararg segments: String) = SegnoClient.ConnectAnswer(200, liveBody, null)
        override suspend fun post(bodyJson: String, vararg segments: String, once: Boolean): SegnoClient.ConnectAnswer {
            posts.add(segments.joinToString("/") to bodyJson)
            return onPost(bodyJson)
        }
        override suspend fun patch(bodyJson: String, vararg segments: String): SegnoClient.ConnectAnswer {
            patches.add(bodyJson)
            return onPatch(bodyJson)
        }
        override suspend fun queueWithSongs(queueId: String): Pair<SegnoClient.ConnectAnswer, QueueWithSongs?> {
            val pair = queues[queueId] ?: return SegnoClient.ConnectAnswer(404, """{"code":"not_found"}""", null) to null
            return SegnoClient.ConnectAnswer(200, pair.first, null) to pair.second
        }
        override suspend fun plays(bodyJson: String): SegnoClient.ConnectAnswer {
            playsUploads.add(bodyJson)
            return onPlays(bodyJson)
        }
    }

    private fun livePlayingJson(rev: Long, activeDevice: String, songId: String = "so_1", posMs: Long = 1500): String = """{
        "liveRevision": $rev,
        "serverTime": "2026-12-22T04:00:00.100Z",
        "queue": {
            "id": "q_1",
            "name": "Test",
            "itemsVersion": 1,
            "entries": [
                {"entryId": "e_1", "songId": "so_1", "albumId": "al_1", "durationMs": 60000},
                {"entryId": "e_2", "songId": "so_2", "albumId": "al_1", "durationMs": 60000}
            ],
            "playback": {"entryId": "e_1", "songId": "$songId", "index": 0, "positionMs": $posMs, "playInstanceId": "pi_1"},
            "positionMsAt": $posMs,
            "state": "playing",
            "repeat": "off",
            "version": $rev
        },
        "activePlayer": {"deviceId": "$activeDevice", "deviceName": "Dev", "expiresAt": "2026-12-22T04:01:10.000Z", "activationKind": "play"},
        "devices": []
    }"""

    private fun seedQueue(transport: FakeTransport) {
        val entries = listOf(
            SegnoQueueEntry("e_1", "so_1", "al_1", 60000),
            SegnoQueueEntry("e_2", "so_2", "al_1", 60000),
        )
        val q = SegnoQueue(
            id = "q_1",
            name = "Test",
            itemsVersion = 1,
            entries = entries,
            playback = SegnoPlaybackRef("e_1", "so_1", 0, 1500, "pi_1"),
            state = "playing",
            version = 1,
        ).hydrate()
        val raw = """{"id":"q_1","name":"Test","itemsVersion":1,"entries":[{"entryId":"e_1","songId":"so_1","albumId":"al_1","durationMs":60000},{"entryId":"e_2","songId":"so_2","albumId":"al_1","durationMs":60000}],"playback":{"entryId":"e_1","songId":"so_1","index":0,"positionMs":1500,"playInstanceId":"pi_1"},"positionMsAt":1500,"state":"playing","version":1}"""
        transport.queues["q_1"] = raw to QueueWithSongs(q, mapOf("so_1" to Song("so_1", "One"), "so_2" to Song("so_2", "Two")))
    }

    private fun liveEnvelope(rev: Long, liveJson: String): String =
        """{"id":"$rev","type":"live.updated","serverTime":"2026-12-22T04:00:00.100Z","data":{"liveRevision":$rev,"serverTime":"2026-12-22T04:00:00.100Z","live":$liveJson}}"""

    private fun TestScope.makeRig(outbox: OutboxStorage? = null): Triple<ConnectMachine, FakeTransport, FakePlayer> {
        val transport = FakeTransport()
        seedQueue(transport)
        val player = FakePlayer()
        val store = LiveStore()
        var mono = 10_000L
        val machine = ConnectMachine(
            deviceId = "d_phone",
            scope = backgroundScope,
            transport = transport,
            store = store,
            outboxStorage = outbox,
            monotonicMs = { mono },
            wallMs = { 1_766_376_000_000L + mono },
        )
        machine.attachPlayer(player)
        machine.start()
        machine.wsConnected()
        runCurrent()
        return Triple(machine, transport, player)
    }

    @Test fun activatesLocallyTakesOverAndStopsOnRemoteTakeover() = runTest {
        val (machine, _, player) = makeRig()
        machine.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_phone", "so_1", 1500)))
        runCurrent()
        assertTrue(machine.isOnlineActive())
        assertTrue(player.calls.any { it == "install:so_1@1500:true" })

        // Another device takes over -> immediate local Stop.
        machine.wsFrame(liveEnvelope(11, livePlayingJson(11, "d_mac", "so_1", 1500)))
        runCurrent()
        assertFalse(machine.isOnlineActive())
        assertEquals("stop", player.calls.last())
        machine.close()
    }

    @Test fun headphonePauseHereStopsImmediatelyInhibitsAndSendsPause() = runTest {
        val (machine, transport, player) = makeRig()
        machine.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_phone")))
        runCurrent()
        assertTrue(machine.isOnlineActive())

        machine.pauseHere()
        runCurrent()
        assertFalse(machine.isOnlineActive())
        assertTrue(machine.outputInhibited())
        assertEquals("stop", player.calls.last())
        assertTrue(transport.posts.any { it.second.contains(""""action":"pause"""") })
        machine.close()
    }

    @Test fun trackEndPersistsAndUploadsCompletedPlay() = runTest {
        var persisted: String? = null
        val outbox = object : OutboxStorage {
            override fun load(): String? = persisted
            override fun save(playsJson: String) { persisted = playsJson }
        }
        val (machine, transport, player) = makeRig(outbox)
        machine.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_phone")))
        runCurrent()

        player.finishCurrentTrack()
        runCurrent()
        assertTrue("expected POST /plays upload", transport.playsUploads.isNotEmpty())
        assertTrue(transport.playsUploads.first().contains(""""playInstanceId":"pi_1""""))
        assertTrue(transport.playsUploads.first().contains(""""songId":"so_1""""))
        machine.close()
    }

    @Test fun mobileOfflineFallbackKeepsPlayingAndYieldsIfAnotherDevicePlaysOnReconnect() = runTest {
        val (machine, _, player) = makeRig()
        machine.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_phone")))
        runCurrent()
        assertTrue(machine.isOnlineActive())

        // Network drops (not explicit quit) -> transitions smoothly to OfflineLocal without stopping audio!
        machine.wsDisconnected(explicitQuit = false)
        runCurrent()
        assertTrue(machine.isOfflineLocal())
        assertFalse(player.calls.contains("stop"))

        // Reconnect while Mac started playing -> yields cleanly and stops local audio.
        machine.wsConnected()
        runCurrent()
        machine.wsFrame(liveEnvelope(12, livePlayingJson(12, "d_mac")))
        runCurrent()
        assertFalse(machine.isOfflineLocal())
        assertFalse(machine.isOnlineActive())
        assertEquals("stop", player.calls.last())
        machine.close()
    }

    @Test fun pauseDoesNotOvertakeInFlightPatch() = runTest {
        val (machine, transport, player) = makeRig()
        val patchGate = CompletableDeferred<SegnoClient.ConnectAnswer>()
        transport.onPatch = { patchGate.await() }
        machine.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_phone")))
        runCurrent()

        // Trigger a PATCH /live/playback via natural advance, hold it, then press Pause.
        player.finishCurrentTrack()
        runCurrent()
        assertEquals(1, transport.patches.size)

        val pauseJob = backgroundScope.launch { machine.press("""{"action":"pause"}""") }
        runCurrent()
        assertTrue("Pause must wait while PATCH is in flight", transport.posts.none { it.second.contains(""""action":"pause"""") })

        patchGate.complete(SegnoClient.ConnectAnswer(200, """{"liveRevision":11,"itemsVersion":1,"serverTime":"2026-12-22T04:01:00.000Z","expiresAt":"2026-12-22T04:02:10.000Z"}""", null))
        runCurrent()
        assertTrue("Pause sent immediately after PATCH completed", transport.posts.any { it.second.contains(""""action":"pause"""") })
        pauseJob.join()
        machine.close()
    }
}
