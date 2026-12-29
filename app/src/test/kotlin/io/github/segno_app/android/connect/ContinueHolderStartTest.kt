package io.github.segno_app.android.connect

import io.github.segno_app.core.connect.ConnectMachine
import io.github.segno_app.core.connect.ConnectTransport
import io.github.segno_app.core.connect.LiveStore
import io.github.segno_app.core.model.Song
import io.github.segno_app.core.playback.FakeAudioEngine
import io.github.segno_app.core.playback.PlaybackController
import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.playback.TrackSource
import io.github.segno_app.core.queues.QueueWithSongs
import io.github.segno_app.core.queues.SegnoPlaybackRef
import io.github.segno_app.core.queues.SegnoQueue
import io.github.segno_app.core.queues.SegnoQueueEntry
import io.github.segno_app.core.segno.SegnoClient
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Continue under Connect v2: server activates this phone at a saved resume point (`live.updated` with
 * `activePlayer == d_phone`), and `ConnectMachine` installs the queue in [EngineHolderPlayer] at that exact point.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContinueHolderStartTest {
    private val items = listOf("so_0", "so_1", "so_2", "so_3")

    private fun entries() = items.mapIndexed { i, id -> SegnoQueueEntry("e_$i", id, "al", 301_000) }

    private fun queue(at: Int, positionMs: Long, missing: Set<String> = emptySet()) = QueueWithSongs(
        SegnoQueue(
            id = "q_1",
            itemsVersion = 5,
            entries = entries(),
            playback = SegnoPlaybackRef("e_$at", items[at], at, positionMs, "pi_1"),
            positionMsAt = positionMs,
            state = "playing",
            version = 5,
        ).hydrate(),
        items.filterNot { it in missing }.associateWith { Song(it, "Song $it") },
    )

    private fun entriesJson() = items.mapIndexed { i, id -> """{"entryId":"e_$i","songId":"$id","albumId":"al","durationMs":301000}""" }.joinToString(",")

    private fun liveEnvelope(at: Int, positionMs: Long): String {
        val entriesJson = entriesJson()
        return """{"id":"10","type":"live.updated","serverTime":"2026-12-22T04:00:00.100Z","data":{"liveRevision":10,"serverTime":"2026-12-22T04:00:00.100Z","live":{
            "liveRevision":10,"serverTime":"2026-12-22T04:00:00.100Z",
            "queue":{"id":"q_1","itemsVersion":5,"entries":[$entriesJson],
                "playback":{"entryId":"e_$at","songId":"${items[at]}","index":$at,"positionMs":$positionMs,"playInstanceId":"pi_1"},
                "positionMsAt":$positionMs,"state":"playing","version":5},
            "activePlayer":{"deviceId":"d_phone","deviceName":"Phone","expiresAt":"2026-12-22T04:01:10.000Z","activationKind":"play"},
            "devices":[]}}}"""
    }

    private inner class Rig(scope: TestScope, read: () -> QueueWithSongs) {
        val engine = FakeAudioEngine()
        val player = EngineHolderPlayer(PlaybackController(engine), scope.backgroundScope) {
            QueueEntry(it.id, durationMs = 301_000, source = TrackSource.CachedFile("/cache/${it.id}"))
        }
        val posts = mutableListOf<String>()
        val patches = mutableListOf<String>()
        val playsUploads = mutableListOf<String>()
        var onPost: (String) -> SegnoClient.ConnectAnswer = { SegnoClient.ConnectAnswer(200, """{"liveRevision":11}""", null) }
        val transport = object : ConnectTransport {
            override suspend fun get(vararg segments: String) = SegnoClient.ConnectAnswer(200, """{"liveRevision":1,"serverTime":"2026-12-22T04:00:00.000Z","queue":null,"activePlayer":null,"devices":[]}""", null)
            override suspend fun post(bodyJson: String, vararg segments: String, once: Boolean): SegnoClient.ConnectAnswer {
                posts.add(bodyJson)
                return onPost(bodyJson)
            }
            override suspend fun patch(bodyJson: String, vararg segments: String): SegnoClient.ConnectAnswer {
                patches.add(bodyJson)
                return SegnoClient.ConnectAnswer(200, """{"liveRevision":11,"itemsVersion":5,"serverTime":"2026-12-22T04:00:05.000Z","expiresAt":"2026-12-22T04:01:15.000Z"}""", null)
            }
            override suspend fun queueWithSongs(queueId: String) = SegnoClient.ConnectAnswer(200, """{"id":"q_1","itemsVersion":5,"entries":[${entriesJson()}],"state":"playing","version":5}""", null) to read()
            override suspend fun plays(bodyJson: String): SegnoClient.ConnectAnswer {
                playsUploads.add(bodyJson)
                return SegnoClient.ConnectAnswer(200, """{"accepted":[],"rejected":[]}""", null)
            }
        }
        val machine = ConnectMachine(
            "d_phone", scope.backgroundScope, transport, LiveStore(),
            ioDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(scope.testScheduler),
            monotonicMs = { 10_000L }, wallMs = { 1_766_376_000_000L },
        )
        val started get() = engine.loadCalls.last()
        init {
            machine.attachPlayer(player)
            machine.start()
            machine.wsConnected()
        }
    }

    @Test fun activeLiveInstallsAtTheSavedPoint() = runTest {
        val rig = Rig(this) { queue(2, 69_000) }
        runCurrent()
        rig.machine.wsFrame(liveEnvelope(2, 69_000))
        runCurrent()
        assertTrue(rig.machine.isOnlineActive())
        assertEquals("/cache/so_2", (rig.started.current.source as TrackSource.CachedFile).path)
        assertEquals(69_000L, rig.started.startPositionMs)
        rig.machine.close()
    }

    @Test fun aMissingResumeSongStartsTheNextOneAtZeroAndReconcilesPlayAttribution() = runTest {
        val rig = Rig(this) { queue(2, 69_000, missing = setOf("so_2")) }
        runCurrent()
        rig.machine.wsFrame(liveEnvelope(2, 69_000))
        runCurrent()
        assertEquals("/cache/so_3", (rig.started.current.source as TrackSource.CachedFile).path)
        assertEquals(0L, rig.started.startPositionMs)
        assertTrue("expected PATCH /live/playback reconciliation to so_3: ${rig.patches}",
            rig.patches.any { it.contains(""""songId":"so_3"""") && it.contains(""""entryId":"e_3"""") })

        // Finishing so_3 must credit so_3, NOT missing so_2!
        rig.engine.finish()
        runCurrent()
        assertTrue("expected POST /plays upload", rig.playsUploads.isNotEmpty())
        assertTrue("must credit so_3: ${rig.playsUploads}", rig.playsUploads.first().contains(""""songId":"so_3""""))
        assertTrue("must not credit missing so_2: ${rig.playsUploads}", !rig.playsUploads.first().contains(""""songId":"so_2""""))
        assertTrue("must not reuse so_2's playInstanceId pi_1: ${rig.playsUploads}", !rig.playsUploads.first().contains(""""playInstanceId":"pi_1""""))
        rig.machine.close()
    }
}
