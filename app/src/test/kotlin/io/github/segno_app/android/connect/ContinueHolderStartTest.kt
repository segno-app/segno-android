package io.github.segno_app.android.connect

import io.github.segno_app.core.connect.HolderExecutor
import io.github.segno_app.core.connect.HolderSession
import io.github.segno_app.core.connect.QueueCommand
import io.github.segno_app.core.model.Song
import io.github.segno_app.core.playback.FakeAudioEngine
import io.github.segno_app.core.playback.PlaybackController
import io.github.segno_app.core.playback.QueueEntry
import io.github.segno_app.core.playback.TrackSource
import io.github.segno_app.core.queues.Lease
import io.github.segno_app.core.queues.QueueWithSongs
import io.github.segno_app.core.queues.SegnoQueue
import io.github.segno_app.core.testing.ScriptedHolderTransport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * wide-layouts §2: Continue under Connect. Segno answers the `load` with `play_here` and the queue at the saved point;
 * `ConnectPlayback.outcome` then calls [HolderSession.start] with that queue (`known`), which installs it in the real
 * [EngineHolderPlayer] and engine. (`ConnectPlayback` itself needs the Android service, so the chain starts at the session.)
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ContinueHolderStartTest {
    private val lease = Lease(leaseId = "ls_1", deviceId = "d_phone", renewMs = 30_000)
    private val items = listOf("so_0", "so_1", "so_2", "so_3")

    private fun queue(at: Int, positionMs: Long, missing: Set<String> = emptySet()) = QueueWithSongs(
        SegnoQueue("q_1", items = items, albumIds = items.map { "al" }, currentIndex = at, version = 5, positionMsAt = positionMs, state = "paused"),
        items.filterNot { it in missing }.associateWith { Song(it, "Song $it") })

    private class Rig(scope: TestScope, read: () -> QueueWithSongs) {
        val engine = FakeAudioEngine()
        val player = EngineHolderPlayer(PlaybackController(engine), scope.backgroundScope) {
            QueueEntry(it.id, durationMs = 301_000, source = TrackSource.CachedFile("/cache/${it.id}")) }
        val session = HolderSession(scope.backgroundScope, player, ScriptedHolderTransport { read() })
        val started get() = engine.loadCalls.last()
    }

    @Test fun aPlayHereLoadInstallsAtTheSavedPoint() = runTest {
        val answer = queue(2, 69_000)
        val rig = Rig(this) { answer }; runCurrent()
        assertTrue(rig.session.start("q_1", lease, known = answer.queue)); runCurrent()
        assertEquals("/cache/so_2", (rig.started.current.source as TrackSource.CachedFile).path)
        assertEquals(69_000L, rig.started.startPositionMs)
    }

    @Test fun aMissingResumeSongStartsTheNextOneAtZero() = runTest {
        val answer = queue(2, 69_000, missing = setOf("so_2"))
        val rig = Rig(this) { answer }; runCurrent()
        assertTrue(rig.session.start("q_1", lease, known = answer.queue)); runCurrent()
        assertEquals("/cache/so_3", (rig.started.current.source as TrackSource.CachedFile).path)
        assertEquals(0L, rig.started.startPositionMs)
    }

    /** A Continue sent from another device reaches this phone as a routed `load` (or `switch`) carrying the point. */
    @Test fun aRoutedLoadOrSwitchStartsAtItsPosition() = runTest {
        for (action in listOf(QueueCommand.LOAD, QueueCommand.SWITCH)) {
            val rig = Rig(this) { queue(0, 0) }; runCurrent()
            val executor = HolderExecutor(rig.session, rig.player)
            backgroundScope.launch { executor.handle(QueueCommand("c_$action", "q_1", action, 6, index = 2, positionMs = 69_000, lease = lease), null) }
            runCurrent()
            assertEquals(action, "/cache/so_2", (rig.started.current.source as TrackSource.CachedFile).path)
            assertEquals(action, 69_000L, rig.started.startPositionMs)
        }
    }
}
