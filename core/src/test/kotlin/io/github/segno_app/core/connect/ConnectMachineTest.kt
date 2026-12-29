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
import kotlinx.coroutines.test.StandardTestDispatcher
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
        var livePositionMs: Long = 0L

        override fun positionMs(): Long = livePositionMs

        override fun install(queue: QueueWithSongs, index: Int, positionMs: Long, play: Boolean): Boolean {
            val songId = queue.queue.resolvedItems?.getOrNull(index) ?: return false
            calls.add("install:${queue.queue.id}:$index:$songId@$positionMs:$play")
            livePositionMs = positionMs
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
        override fun seek(positionMs: Long) {
            calls.add("seek:$positionMs")
            livePositionMs = positionMs
            _state.value = _state.value.copy(positionMs = positionMs)
        }
        override fun jump(index: Int, positionMs: Long) { calls.add("jump:$index@$positionMs") }
        override fun next(): Boolean { calls.add("next"); return true }

        fun finishCurrentTrack(nextIndex: Int? = null, nextSongId: String? = null) {
            val s = _state.value
            _state.value = s.copy(
                index = nextIndex ?: s.index,
                songId = nextSongId ?: s.songId,
                advances = s.advances + 1,
            )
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
        var onQueueWithSongs: (suspend (String) -> Pair<SegnoClient.ConnectAnswer, QueueWithSongs?>)? = null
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
            onQueueWithSongs?.let { return it(queueId) }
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

    private data class Rig(
        val machine: ConnectMachine,
        val transport: FakeTransport,
        val player: FakePlayer,
        val store: LiveStore,
    )

    private fun TestScope.makeRig(outbox: OutboxStorage? = null, attachPlayer: Boolean = true): Rig {
        val transport = FakeTransport()
        seedQueue(transport)
        val player = FakePlayer()
        val store = LiveStore()
        val io = StandardTestDispatcher(testScheduler)
        val machine = ConnectMachine(
            deviceId = "d_phone",
            scope = backgroundScope,
            transport = transport,
            store = store,
            outboxStorage = outbox,
            ioDispatcher = io,
            monotonicMs = { 10_000L + testScheduler.currentTime },
            wallMs = { 1_766_376_000_000L + testScheduler.currentTime },
        )
        if (attachPlayer) machine.attachPlayer(player)
        machine.start()
        machine.wsConnected()
        runCurrent()
        return Rig(machine, transport, player, store)
    }

    @Test fun activatesLocallyTakesOverAndStopsOnRemoteTakeover() = runTest {
        val (machine, _, player) = makeRig()
        machine.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_phone", "so_1", 1500)))
        runCurrent()
        assertTrue(machine.isOnlineActive())
        assertTrue(player.calls.any { it == "install:q_1:0:so_1@1500:true" })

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

    @Test fun heartbeatSamplesLivePlayerPositionWithoutStateChange() = runTest {
        val (machine, transport, player) = makeRig()
        machine.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_phone", "so_1", 1500)))
        runCurrent()
        // Advance engine playback position without emitting a state transition.
        player.livePositionMs = 31_500L
        advanceTimeBy(30_001L)
        runCurrent()
        assertTrue("heartbeat must carry live position 31500: ${transport.patches}",
            transport.patches.any { it.contains(""""positionMs":31500""") })
        machine.close()
    }

    @Test fun headphoneUnplugResumesWhenPressedWithTargetHere() = runTest {
        val (machine, transport, player) = makeRig()
        machine.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_phone")))
        runCurrent()
        machine.pauseHere()
        runCurrent()
        assertTrue(machine.outputInhibited())

        transport.posts.clear()
        transport.onPost = { SegnoClient.ConnectAnswer(200, """{"live":${livePlayingJson(12, "d_phone", "so_1", 1500)}}""", null) }
        val outcome = machine.press("""{"action":"play","targetHere":true}""")
        runCurrent()
        assertTrue(outcome is Outcome.Applied)
        assertFalse("targetHere clears headphone inhibition", machine.outputInhibited())
        assertTrue(machine.isOnlineActive())
        assertTrue("must not bounce back with pause", transport.posts.none { it.second.contains(""""action":"pause"""") })
        assertTrue(player.calls.last().startsWith("install:q_1:0:so_1"))
        machine.close()
    }

    @Test fun deferredStartBeforeAttachAndAfterTransientFetchFailureStillInstalls() = runTest {
        // Part A: PlayNow arrives before player is attached -> attaching player installs it immediately.
        val (machineA, _, playerA) = makeRig(attachPlayer = false)
        machineA.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_phone", "so_1", 1500)))
        runCurrent()
        assertTrue(machineA.isOnlineActive())
        assertTrue(playerA.calls.isEmpty())
        machineA.attachPlayer(playerA)
        runCurrent()
        assertTrue("expected install after attach: ${playerA.calls}", playerA.calls.any { it == "install:q_1:0:so_1@1500:true" })
        machineA.close()

        // Part B: First queueWithSongs fails -> retries and installs once fetch succeeds.
        val (machineB, transportB, playerB) = makeRig()
        var attempts = 0
        transportB.onQueueWithSongs = { qid ->
            attempts++
            if (attempts == 1) SegnoClient.ConnectAnswer(503, """{"code":"unavailable"}""", null) to null
            else transportB.queues.getValue(qid).let { SegnoClient.ConnectAnswer(200, it.first, null) to it.second }
        }
        machineB.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_phone", "so_1", 1500)))
        runCurrent()
        assertEquals(1, attempts)
        assertTrue(playerB.calls.isEmpty())
        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals(2, attempts)
        assertTrue("expected install after retry: ${playerB.calls}", playerB.calls.any { it == "install:q_1:0:so_1@1500:true" })
        machineB.close()
    }

    @Test fun previousRestartAtZeroSeeksAndDuplicateEntryPicksExactOccurrence() = runTest {
        val (machine, transport, player) = makeRig()
        val entries = listOf(
            SegnoQueueEntry("e_1", "so_1", "al_1", 60000),
            SegnoQueueEntry("e_2", "so_2", "al_1", 60000),
            SegnoQueueEntry("e_3", "so_1", "al_1", 60000),
        )
        val q = SegnoQueue(
            id = "q_dup", name = "Dup", itemsVersion = 1, entries = entries,
            playback = SegnoPlaybackRef("e_1", "so_1", 0, 20_000, "pi_1"), state = "playing", version = 1,
        ).hydrate()
        val entriesJson = """[{"entryId":"e_1","songId":"so_1","albumId":"al_1","durationMs":60000},{"entryId":"e_2","songId":"so_2","albumId":"al_1","durationMs":60000},{"entryId":"e_3","songId":"so_1","albumId":"al_1","durationMs":60000}]"""
        val raw = """{"id":"q_dup","name":"Dup","itemsVersion":1,"entries":$entriesJson,"playback":{"entryId":"e_1","songId":"so_1","index":0,"positionMs":20000,"playInstanceId":"pi_1"},"positionMsAt":20000,"state":"playing","version":1}"""
        transport.queues["q_dup"] = raw to QueueWithSongs(q, mapOf("so_1" to Song("so_1", "One"), "so_2" to Song("so_2", "Two")))

        fun dupLive(rev: Long, entryId: String, idx: Int, posMs: Long, pi: String) = """{
            "liveRevision":$rev,"serverTime":"2026-12-22T04:00:00.100Z",
            "queue":{"id":"q_dup","name":"Dup","itemsVersion":1,"entries":$entriesJson,
                "playback":{"entryId":"$entryId","songId":"so_1","index":$idx,"positionMs":$posMs,"playInstanceId":"$pi"},
                "positionMsAt":$posMs,"state":"playing","repeat":"off","version":$rev},
            "activePlayer":{"deviceId":"d_phone","deviceName":"Dev","expiresAt":"2026-12-22T04:01:10.000Z","activationKind":"play"},"devices":[]}"""

        machine.wsFrame(liveEnvelope(10, dupLive(10, "e_1", 0, 20_000, "pi_1")))
        runCurrent()
        assertEquals("install:q_dup:0:so_1@20000:true", player.calls.last())

        // Previous at 20s into track 0 -> emits PlayNow(so_1, 0): must seek to 0 instead of returning early!
        player.livePositionMs = 20_000L
        machine.press("""{"action":"previous"}""")
        runCurrent()
        assertEquals("seek:0", player.calls.last())

        // Local Jump to second occurrence of so_1 (entryId e_3, index 2) WITHOUT server snapshot -> must install at index 2!
        machine.press("""{"action":"jump","entryId":"e_3","index":2,"songId":"so_1","positionMs":0}""")
        runCurrent()
        assertEquals("install:q_dup:2:so_1@0:true", player.calls.last())
        machine.close()
    }

    @Test fun offlinePausePreservesLocalQueueInsteadOfClearing() = runTest {
        val (machine, _, player) = makeRig()
        machine.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_phone")))
        runCurrent()
        machine.wsDisconnected(explicitQuit = false)
        runCurrent()
        assertTrue(machine.isOfflineLocal())

        machine.press("""{"action":"pause"}""")
        runCurrent()
        assertEquals("offline pause must pause player, not clear queue", "pause", player.calls.last())
        assertTrue(machine.isOfflineLocal())

        machine.press("""{"action":"play"}""")
        runCurrent()
        assertTrue(player.calls.last().startsWith("install:q_1:0:so_1"))
        machine.close()
    }

    @Test fun slimQueueHydrationDoesNotPublishStaleEntriesAndRepublishesAfterFetch() = runTest {
        val (machine, transport, _, store) = makeRig()
        machine.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_mac", "so_1", 1500)))
        runCurrent()
        assertEquals(listOf("so_1", "so_2"), store.state.value.queue?.resolvedItems)

        // Prepare v2 queue with 3 songs for fetch, held behind a gate.
        val fetchGate = CompletableDeferred<Unit>()
        val entriesV2 = listOf(
            SegnoQueueEntry("e_1", "so_1", "al_1", 60000),
            SegnoQueueEntry("e_2", "so_2", "al_1", 60000),
            SegnoQueueEntry("e_3", "so_3", "al_1", 60000),
        )
        val qV2 = SegnoQueue(id = "q_1", name = "Test", itemsVersion = 2, entries = entriesV2,
            playback = SegnoPlaybackRef("e_1", "so_1", 0, 2000, "pi_1"), state = "playing", version = 11).hydrate()
        val rawV2 = """{"id":"q_1","name":"Test","itemsVersion":2,"entries":[{"entryId":"e_1","songId":"so_1","albumId":"al_1","durationMs":60000},{"entryId":"e_2","songId":"so_2","albumId":"al_1","durationMs":60000},{"entryId":"e_3","songId":"so_3","albumId":"al_1","durationMs":60000}],"playback":{"entryId":"e_1","songId":"so_1","index":0,"positionMs":2000,"playInstanceId":"pi_1"},"positionMsAt":2000,"state":"playing","version":11}"""
        transport.onQueueWithSongs = { _ ->
            fetchGate.await()
            SegnoClient.ConnectAnswer(200, rawV2, null) to QueueWithSongs(qV2, mapOf("so_1" to Song("so_1", "One"), "so_2" to Song("so_2", "Two"), "so_3" to Song("so_3", "Three")))
        }

        // Slim v2 frame (itemsOmitted: true) -> must NOT hydrate stale v1 entries.
        val slimV2 = """{"liveRevision":11,"serverTime":"2026-12-22T04:00:05.000Z","queue":{"id":"q_1","name":"Test","itemsVersion":2,"itemsOmitted":true,"itemCount":3,"playback":{"entryId":"e_1","songId":"so_1","index":0,"positionMs":2000,"playInstanceId":"pi_1"},"positionMsAt":2000,"state":"playing","repeat":"off","version":11},"activePlayer":{"deviceId":"d_mac","deviceName":"Mac","expiresAt":"2026-12-22T04:01:15.000Z","activationKind":"play"},"devices":[]}"""
        machine.wsFrame(liveEnvelope(11, slimV2))
        runCurrent()
        assertNull("must not hydrate stale v1 entries into v2", store.state.value.queue?.entries)

        // Complete fetch -> LiveStore is republished with the fresh v2 entries!
        fetchGate.complete(Unit)
        runCurrent()
        assertEquals(listOf("so_1", "so_2", "so_3"), store.state.value.queue?.resolvedItems)
        machine.close()
    }

    @Test fun transferWaitsForCoalescedSeekPatch() = runTest {
        val (machine, transport, _) = makeRig()
        val firstPatchGate = CompletableDeferred<SegnoClient.ConnectAnswer>()
        val order = CopyOnWriteArrayList<String>()
        var patchCount = 0
        transport.onPatch = { body ->
            val n = ++patchCount
            order.add("patch#$n:$body")
            if (n == 1) firstPatchGate.await()
            else SegnoClient.ConnectAnswer(200, """{"liveRevision":12,"itemsVersion":1,"serverTime":"2026-12-22T04:00:10.000Z","expiresAt":"2026-12-22T04:01:20.000Z"}""", null)
        }
        transport.onPost = { body ->
            order.add("post:$body")
            SegnoClient.ConnectAnswer(200, """{"liveRevision":13}""", null)
        }

        machine.wsFrame(liveEnvelope(10, livePlayingJson(10, "d_phone")))
        runCurrent()

        // First seek holds PATCH #1 in flight; second seek coalesces into pendingPatch; then Transfer is pressed.
        machine.press("""{"action":"seek","positionMs":5000}""")
        runCurrent()
        machine.press("""{"action":"seek","positionMs":12000}""")
        runCurrent()
        val transferJob = backgroundScope.launch { machine.press("""{"action":"transfer","toDeviceId":"d_mac"}""") }
        runCurrent()
        assertEquals(1, order.size)

        // Finish PATCH #1 -> coalesced PATCH #2 (12000ms) MUST go out BEFORE Transfer POST!
        firstPatchGate.complete(SegnoClient.ConnectAnswer(200, """{"liveRevision":11,"itemsVersion":1,"serverTime":"2026-12-22T04:00:08.000Z","expiresAt":"2026-12-22T04:01:18.000Z"}""", null))
        runCurrent()
        transferJob.join()

        assertEquals(3, order.size)
        assertTrue("expected patch#2 before transfer, got $order", order[1].startsWith("patch#2:") && order[1].contains("12000"))
        assertTrue("expected transfer third, got $order", order[2].startsWith("post:") && order[2].contains(""""action":"transfer""""))
        machine.close()
    }

    @Test fun switchingCachedQueuesInstallsNewQueueEvenWhenFirstSongMatches() = runTest {
        val (machine, transport, player) = makeRig()
        // Seed second cached queue q_2 = [so_1, so_3].
        val entries2 = listOf(SegnoQueueEntry("f_1", "so_1", "al_1", 60000), SegnoQueueEntry("f_2", "so_3", "al_2", 60000))
        val q2 = SegnoQueue(id = "q_2", name = "Other", itemsVersion = 1, entries = entries2,
            playback = SegnoPlaybackRef("f_1", "so_1", 0, 0, "pi_q2"), state = "playing", version = 1).hydrate()
        val raw2 = """{"id":"q_2","name":"Other","itemsVersion":1,"entries":[{"entryId":"f_1","songId":"so_1","albumId":"al_1","durationMs":60000},{"entryId":"f_2","songId":"so_3","albumId":"al_2","durationMs":60000}],"playback":{"entryId":"f_1","songId":"so_1","index":0,"positionMs":0,"playInstanceId":"pi_q2"},"positionMsAt":0,"state":"playing","version":1}"""
        transport.queues["q_2"] = raw2 to QueueWithSongs(q2, mapOf("so_1" to Song("so_1", "One"), "so_3" to Song("so_3", "Three")))

        fun liveFor(rev: Long, qid: String, e1: String, s2: String, e2: String, pi: String) = """{
            "liveRevision":$rev,"serverTime":"2026-12-22T04:00:00.100Z",
            "queue":{"id":"$qid","name":"Q","itemsVersion":1,"entries":[{"entryId":"$e1","songId":"so_1","albumId":"al_1","durationMs":60000},{"entryId":"$e2","songId":"$s2","albumId":"al_1","durationMs":60000}],
                "playback":{"entryId":"$e1","songId":"so_1","index":0,"positionMs":0,"playInstanceId":"$pi"},
                "positionMsAt":0,"state":"playing","repeat":"off","version":$rev},
            "activePlayer":{"deviceId":"d_phone","deviceName":"Dev","expiresAt":"2026-12-22T04:01:10.000Z","activationKind":"play"},"devices":[]}"""

        // Cache q_2 first, then play q_1 at index 0 (so_1), then switch back to q_2 at index 0 (so_1).
        machine.wsFrame(liveEnvelope(10, liveFor(10, "q_2", "f_1", "so_3", "f_2", "pi_a")))
        runCurrent()
        assertEquals("install:q_2:0:so_1@0:true", player.calls.last())

        machine.wsFrame(liveEnvelope(11, liveFor(11, "q_1", "e_1", "so_2", "e_2", "pi_b")))
        runCurrent()
        assertEquals("install:q_1:0:so_1@0:true", player.calls.last())

        machine.wsFrame(liveEnvelope(12, liveFor(12, "q_2", "f_1", "so_3", "f_2", "pi_c")))
        runCurrent()
        assertEquals("must install q_2 instead of seeking q_1 in place", "install:q_2:0:so_1@0:true", player.calls.last())
        machine.close()
    }

    @Test fun offlineMissingSongSkipsAndCreditsActualPlayableSong() = runTest {
        val persisted = CopyOnWriteArrayList<String>()
        val outbox = object : OutboxStorage {
            override fun load(): String? = null
            override fun save(playsJson: String) { persisted.add(playsJson) }
        }
        val (machine, transport, player) = makeRig(outbox)
        // [so_1, missing so_2, so_3, so_4]
        val entries = listOf(
            SegnoQueueEntry("e_1", "so_1", "al_1", 60000),
            SegnoQueueEntry("e_2", "so_2", "al_1", 60000),
            SegnoQueueEntry("e_3", "so_3", "al_1", 60000),
            SegnoQueueEntry("e_4", "so_4", "al_1", 60000),
        )
        val q = SegnoQueue(id = "q_miss", name = "Miss", itemsVersion = 1, entries = entries,
            playback = SegnoPlaybackRef("e_1", "so_1", 0, 0, "pi_1"), state = "playing", version = 1).hydrate()
        val entriesJson = """[{"entryId":"e_1","songId":"so_1","albumId":"al_1","durationMs":60000},{"entryId":"e_2","songId":"so_2","albumId":"al_1","durationMs":60000},{"entryId":"e_3","songId":"so_3","albumId":"al_1","durationMs":60000},{"entryId":"e_4","songId":"so_4","albumId":"al_1","durationMs":60000}]"""
        val raw = """{"id":"q_miss","name":"Miss","itemsVersion":1,"entries":$entriesJson,"playback":{"entryId":"e_1","songId":"so_1","index":0,"positionMs":0,"playInstanceId":"pi_1"},"positionMsAt":0,"state":"playing","version":1}"""
        // so_2 is missing!
        transport.queues["q_miss"] = raw to QueueWithSongs(q, mapOf("so_1" to Song("so_1", "1"), "so_3" to Song("so_3", "3"), "so_4" to Song("so_4", "4")))

        val liveJson = """{"liveRevision":10,"serverTime":"2026-12-22T04:00:00.100Z",
            "queue":{"id":"q_miss","name":"Miss","itemsVersion":1,"entries":$entriesJson,
                "playback":{"entryId":"e_1","songId":"so_1","index":0,"positionMs":0,"playInstanceId":"pi_1"},
                "positionMsAt":0,"state":"playing","repeat":"off","version":10},
            "activePlayer":{"deviceId":"d_phone","deviceName":"Dev","expiresAt":"2026-12-22T04:01:10.000Z","activationKind":"play"},"devices":[]}"""
        machine.wsFrame(liveEnvelope(10, liveJson))
        runCurrent()
        machine.wsDisconnected(explicitQuit = false)
        runCurrent()
        assertTrue(machine.isOfflineLocal())

        // Disconnect network for queue fetches too, finish so_1 -> skips missing so_2, installs so_3, reconciles Rust to so_3.
        transport.onQueueWithSongs = { _ -> SegnoClient.ConnectAnswer(0, "", null) to null }
        player.finishCurrentTrack(nextIndex = 2, nextSongId = "so_3")
        runCurrent()
        assertEquals("install:q_miss:2:so_3@0:true", player.calls.last())

        // Finish so_3 -> outbox MUST credit so_1 and so_3, NEVER missing so_2!
        player.finishCurrentTrack(nextIndex = 3, nextSongId = "so_4")
        runCurrent()
        val lastOutbox = persisted.last()
        assertTrue("expected so_1 in outbox: $lastOutbox", lastOutbox.contains(""""songId":"so_1""""))
        assertTrue("expected so_3 in outbox: $lastOutbox", lastOutbox.contains(""""songId":"so_3""""))
        assertFalse("must NOT credit missing so_2: $lastOutbox", lastOutbox.contains(""""songId":"so_2""""))
        machine.close()
    }

    @Test fun missingFinalSongStopsInsteadOfLoopingPreviousTrack() = runTest {
        val (machine, transport, player) = makeRig()
        // [so_1, missing so_2] with repeat = off
        val entries = listOf(SegnoQueueEntry("e_1", "so_1", "al_1", 60000), SegnoQueueEntry("e_2", "so_2", "al_1", 60000))
        val q = SegnoQueue(id = "q_tail", name = "Tail", itemsVersion = 1, entries = entries,
            playback = SegnoPlaybackRef("e_1", "so_1", 0, 0, "pi_1"), state = "playing", version = 1).hydrate()
        val entriesJson = """[{"entryId":"e_1","songId":"so_1","albumId":"al_1","durationMs":60000},{"entryId":"e_2","songId":"so_2","albumId":"al_1","durationMs":60000}]"""
        val raw = """{"id":"q_tail","name":"Tail","itemsVersion":1,"entries":$entriesJson,"playback":{"entryId":"e_1","songId":"so_1","index":0,"positionMs":0,"playInstanceId":"pi_1"},"positionMsAt":0,"state":"playing","version":1}"""
        transport.queues["q_tail"] = raw to QueueWithSongs(q, mapOf("so_1" to Song("so_1", "1")))

        val liveJson = """{"liveRevision":10,"serverTime":"2026-12-22T04:00:00.100Z",
            "queue":{"id":"q_tail","name":"Tail","itemsVersion":1,"entries":$entriesJson,
                "playback":{"entryId":"e_1","songId":"so_1","index":0,"positionMs":0,"playInstanceId":"pi_1"},
                "positionMsAt":0,"state":"playing","repeat":"off","version":10},
            "activePlayer":{"deviceId":"d_phone","deviceName":"Dev","expiresAt":"2026-12-22T04:01:10.000Z","activationKind":"play"},"devices":[]}"""
        machine.wsFrame(liveEnvelope(10, liveJson))
        runCurrent()
        val installsBefore = player.calls.count { it.startsWith("install:") }

        // Finishing so_1 advances Rust to missing so_2 -> must STOP/PAUSE cleanly, NOT loop back to so_1!
        player.finishCurrentTrack()
        runCurrent()
        assertEquals("must not reinstall so_1 in a loop", installsBefore, player.calls.count { it.startsWith("install:") })
        assertEquals("stop", player.calls.last())
        assertTrue("must pause on server: ${transport.posts}", transport.posts.any { it.second.contains(""""action":"pause"""") })
        machine.close()
    }
}
