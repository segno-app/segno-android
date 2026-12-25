package io.github.segno_app.core.sync

import io.github.segno_app.core.playback.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/**
 * The local queue keeper (the local copy only; the live queue is Segno's): every boundary writes the local copy once,
 * then runs `onSaved`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QueueSyncTest {
    private fun copy(vararg ids: String, index: Int, position: Long = 777) =
        LocalQueueCopy(ids.map { LocalQueueCopy.Entry(it) }, index, position)
    private val LocalQueueCopy.ids get() = entries.map { it.songId }
    private fun TestScope.immediate() = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))

    @Test fun cacheRestorationGateWaitsForTheLocalLookup() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        val response = CompletableDeferred<LocalQueueCopy?>()
        val coordinator = QueueSync(player, backgroundScope, loadLocal = { response.await() })
        advanceTimeBy(2000); runCurrent()
        assertFalse(coordinator.initialQueueResolved)
        response.complete(copy("a", "b", index = 1)); runCurrent()
        assertTrue(coordinator.initialQueueResolved)
        assertEquals(listOf("a", "b"), player.queue.map { it.songId })
        coordinator.close()
    }

    @Test fun aStartRestoresTheLocalQueuePaused() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        val local = mutableListOf<LocalQueueCopy>()
        val coordinator = QueueSync(player, backgroundScope, { local += it }, loadLocal = { copy("c", "a", index = 1, position = 4_321) })
        advanceTimeBy(2_000); runCurrent()
        assertEquals(listOf("c", "a"), player.queue.map { it.songId })
        assertEquals(1, player.currentIndex)
        assertEquals(4_321L, player.positionMs)
        assertFalse("restored paused", player.isPlaying)
        assertEquals("the restore writes the same copy back once", listOf(listOf("c", "a")), local.map { it.ids })
        advanceTimeBy(60_000); runCurrent()
        assertEquals(1, local.size)
        coordinator.close()
    }

    @Test fun pauseWritesOnceAndPausedSeeksWriteNothing() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        val saves = mutableListOf<LocalQueueCopy>()
        val coordinator = QueueSync(player, backgroundScope, { saves += it })
        runCurrent()
        player.replaceQueue(listOf(QueueEntry("a"), QueueEntry("b")))
        runCurrent(); advanceTimeBy(251); runCurrent()
        assertEquals(1, saves.size)
        player.seek(12345); player.pause(); runCurrent()
        assertEquals(2, saves.size); assertEquals(12345, saves.last().positionMs)
        player.seek(99999); runCurrent(); advanceTimeBy(60_000); runCurrent()
        assertEquals(2, saves.size)
        player.play(); runCurrent(); advanceTimeBy(501); runCurrent()
        assertEquals(3, saves.size)
        advanceTimeBy(15_000); runCurrent(); assertEquals(4, saves.size)
        player.seek(23_456); coordinator.terminationSave()!!.invoke(); assertEquals(5, saves.size)
        assertEquals(23_456, saves.last().positionMs)
        coordinator.close()
    }

    @Test fun immediatePausedReplacementNeverSavesAnEmptyOrIntermediateQueue() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        val saves = mutableListOf<LocalQueueCopy>()
        val coordinator = QueueSync(player, immediate(), { saves += it })
        runCurrent()
        player.replaceQueue(listOf(QueueEntry("a"), QueueEntry("b")), 1, 12345, startsPlaying = false)
        runCurrent(); advanceTimeBy(60_000); runCurrent()
        assertEquals(listOf(Triple(listOf("a", "b"), 1, 12345L)), saves.map { Triple(it.ids, it.currentIndex, it.positionMs) })
        saves.clear()
        player.replaceQueue(listOf(QueueEntry("c")), 0, 0, startsPlaying = false)
        runCurrent()
        assertEquals(listOf(Triple(listOf("c"), 0, 0L)), saves.map { Triple(it.ids, it.currentIndex, it.positionMs) })
        coordinator.close()
    }

    @Test fun immediatePausedEnqueueIntoEmptyQueueSavesTheSelection() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        val saves = mutableListOf<LocalQueueCopy>()
        val coordinator = QueueSync(player, immediate(), { saves += it })
        runCurrent()
        player.enqueue(listOf(QueueEntry("a"), QueueEntry("b")))
        runCurrent()
        assertEquals(listOf(Triple(listOf("a", "b"), 0, 0L)), saves.map { Triple(it.ids, it.currentIndex, it.positionMs) })
        coordinator.close()
    }

    @Test fun reschedulingTheLookupCancelsTheReadInFlight() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        val gates = mutableListOf<CompletableDeferred<LocalQueueCopy?>>()
        var cancelled = 0
        val coordinator = QueueSync(player, backgroundScope, loadLocal = {
            val gate = CompletableDeferred<LocalQueueCopy?>().also { gates += it }
            try { gate.await() } catch (e: CancellationException) { cancelled++; throw e }
        })
        advanceTimeBy(251); runCurrent()
        assertEquals(1, gates.size)
        coordinator.scheduleRefresh(100)
        runCurrent()
        assertEquals(1, cancelled)
        advanceTimeBy(101); runCurrent()
        assertEquals(2, gates.size)
        gates[0].complete(copy("x", index = 0)); runCurrent()
        assertTrue("a cancelled read restores nothing", player.queue.isEmpty())
        gates[1].complete(copy("y", index = 0)); runCurrent()
        assertEquals(listOf("y"), player.queue.map { it.songId })
        coordinator.close()
    }

    @Test fun aLocalQueueCancelsTheLookupSoALateReadCannotReplaceIt() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        val gate = CompletableDeferred<LocalQueueCopy?>()
        var cancelled = 0
        val coordinator = QueueSync(player, backgroundScope, loadLocal = {
            try { gate.await() } catch (e: CancellationException) { cancelled++; throw e }
        })
        advanceTimeBy(251); runCurrent()
        player.replaceQueue(listOf(QueueEntry("local")), startsPlaying = false); runCurrent()
        assertEquals(1, cancelled)
        gate.complete(copy("old", index = 0)); runCurrent(); advanceTimeBy(1_000); runCurrent()
        assertEquals(listOf("local"), player.queue.map { it.songId })
        assertNotNull(coordinator.terminationSave())
        coordinator.close()
    }

    @Test fun exitSaveWaitsForTheWriteInFlightAndLandsAfterIt() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        val gate = CompletableDeferred<Unit>()
        val written = mutableListOf<LocalQueueCopy>()
        val coordinator = QueueSync(player, backgroundScope, {
            if (written.isEmpty() && !gate.isCompleted) gate.await()
            written += it
        })
        runCurrent()
        player.replaceQueue(listOf(QueueEntry("a"), QueueEntry("b")), 0, 1000, startsPlaying = false)
        runCurrent()   // the pause-boundary write is suspended inside the file write
        player.seek(5000)
        val exiting = launch { coordinator.terminationSave()!!.invoke() }
        runCurrent(); gate.complete(Unit); runCurrent(); exiting.join()
        assertEquals(5000L, written.last().positionMs)
        assertEquals(written.map { it.positionMs }, written.map { it.positionMs }.sorted())
        coordinator.close()
    }

    @Test fun staleExitSaveNeverOverwritesANewerPeriodicSave() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        val written = mutableListOf<LocalQueueCopy>()
        val coordinator = QueueSync(player, backgroundScope, { written += it })
        runCurrent()
        player.replaceQueue(listOf(QueueEntry("a"), QueueEntry("b")), 0, 1000, startsPlaying = true)
        runCurrent(); advanceTimeBy(251); runCurrent()
        val exit = coordinator.terminationSave()!!   // onTaskRemoved while playback continues
        player.seek(9000)
        advanceTimeBy(15_000); runCurrent()
        val newest = written.last()
        assertEquals(9000L, newest.positionMs)
        exit(); runCurrent()
        assertEquals(newest, written.last())
        coordinator.close()
    }

    /**
     * With the screen off there is no 15 s save; the boundaries save at once: queue edit, skip and natural track
     * change, pause and stop (exact position), exit. Every boundary write reports through onSaved (the plays batch rides
     * along).
     */
    @Test fun screenOffSavesAtBoundariesAndTheLocalCopyEveryMinute() = runTest {
        val engine = FakeAudioEngine()
        val player = PlaybackController(engine)
        val saves = mutableListOf<LocalQueueCopy>()
        var saved = 0
        val coordinator = QueueSync(player, backgroundScope, { saves += it }, screenOn = { false }, onSaved = { saved++ })
        runCurrent()
        player.replaceQueue(listOf(QueueEntry("a"), QueueEntry("b"), QueueEntry("c"), QueueEntry("d")), 0, 0, startsPlaying = true)
        runCurrent(); advanceTimeBy(251); runCurrent()
        assertEquals("queue edit saves at once", 1, saves.size)
        advanceTimeBy(59_000); runCurrent()
        assertEquals("not yet a minute", 1, saves.size)
        advanceTimeBy(2_000); runCurrent()
        assertEquals("one local copy after a minute", 2, saves.size)
        assertEquals("the minute copy is no boundary: no onSaved", 1, saved)
        player.next(); runCurrent(); advanceTimeBy(501); runCurrent()
        assertEquals("skip saves at once", 3, saves.size); assertEquals(1, saves.last().currentIndex)
        engine.advance(); runCurrent(); advanceTimeBy(501); runCurrent()
        assertEquals("natural track change saves", 4, saves.size); assertEquals(2, saves.last().currentIndex)
        engine.position = 77_777
        player.pause(); runCurrent()
        assertEquals("pause saves at once", 5, saves.size); assertEquals("exact pause position", 77_777, saves.last().positionMs)
        advanceTimeBy(10 * 60_000L); runCurrent()
        assertEquals("paused: nothing", 5, saves.size)
        player.play(); runCurrent(); advanceTimeBy(501); runCurrent()
        assertEquals("resume saves", 6, saves.size)
        engine.position = 88_888
        coordinator.terminationSave()!!.invoke()
        assertEquals("task removed / destroy saves the exact position", 7, saves.size)
        assertEquals(2, saves.last().currentIndex); assertEquals(88_888, saves.last().positionMs)
        assertEquals(6, saved)
        coordinator.close()
    }

    @Test fun screenOnKeepsTheFifteenSecondTickAndStopSaves() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        val saves = mutableListOf<LocalQueueCopy>()
        var saved = 0
        var screenOn = true
        val coordinator = QueueSync(player, backgroundScope, { saves += it }, screenOn = { screenOn }, onSaved = { saved++ })
        runCurrent()
        player.replaceQueue(listOf(QueueEntry("a"), QueueEntry("b")), 0, 0, startsPlaying = true)
        runCurrent(); advanceTimeBy(251); runCurrent()
        assertEquals(1, saves.size)
        advanceTimeBy(15_000); runCurrent()
        assertEquals("screen on: the 15 s tick", 2, saves.size)
        advanceTimeBy(15_000); runCurrent()
        assertEquals(3, saves.size)
        assertEquals("each tick is a write with onSaved", 3, saved)
        screenOn = false
        advanceTimeBy(30_000); runCurrent()
        assertEquals("screen off: no 15 s tick", 3, saves.size)
        player.stop(); runCurrent()
        assertEquals("stop saves at once", 4, saves.size)
        coordinator.close()
    }

    /** The keeper's network refresh and 60 s loop are gone (the queue link owns the network callback). */
    @Test fun afterTheFirstLookupNothingIsReadAgain() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        var loads = 0
        var fail = true
        val coordinator = QueueSync(player, backgroundScope,
            loadLocal = { loads++; if (fail) throw java.io.IOException() else null })
        advanceTimeBy(251); runCurrent()
        assertEquals(1, loads)
        fail = false
        advanceTimeBy(2_001); runCurrent()
        assertEquals("a failed read is no copy: the lookup is done", 1, loads)
        assertTrue(coordinator.initialQueueResolved)
        repeat(3) { coordinator.cameToFront(); advanceTimeBy(60_001); runCurrent() }
        assertEquals("after the first lookup nothing is read again", 1, loads)
        coordinator.close()
    }

    /** A first lookup skipped while an Auto start was pending (the start never played) runs when the app comes to the front. */
    @Test fun aSkippedFirstLookupRunsOnTheNextStart() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        var loads = 0
        val coordinator = QueueSync(player, backgroundScope, loadLocal = { loads++; copy("a", "b", index = 1) })
        coordinator.expectStart()
        advanceTimeBy(QueueSync.START_WINDOW_MS + 1); runCurrent()
        assertEquals("skipped at +250 ms, nothing after the start window", 0, loads)
        assertFalse(coordinator.initialQueueResolved)
        coordinator.cameToFront(); advanceTimeBy(251); runCurrent()
        assertEquals(1, loads)
        assertTrue(coordinator.initialQueueResolved)
        assertEquals("restored paused", listOf("a", "b"), player.queue.map { it.songId })
        assertFalse(player.isPlaying)
        coordinator.close()
    }

    /**
     * The engine emptied because Connect took the queue elsewhere (stop, transfer, lease gone) keeps the saved
     * copy: the offline fallback plays it later. An own clear (offline, Connect not active) still deletes it (empty copy).
     */
    @Test fun anEngineEmptiedUnderConnectKeepsTheSavedCopy() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        val saves = mutableListOf<LocalQueueCopy>()
        var connect = true
        val coordinator = QueueSync(player, backgroundScope, { saves += it }, keepsCopyWhenEmptied = { connect })
        runCurrent()
        player.replaceQueue(listOf(QueueEntry("a"), QueueEntry("b")))
        runCurrent(); advanceTimeBy(251); runCurrent()
        player.pause(); runCurrent()
        player.clear(); runCurrent(); advanceTimeBy(1_000); runCurrent()
        coordinator.terminationSave()?.invoke()
        assertTrue("no empty copy (it deletes the file)", saves.none { it.isEmpty })
        connect = false
        player.replaceQueue(listOf(QueueEntry("c")), 0, 0, startsPlaying = false); runCurrent()
        player.clear(); runCurrent(); advanceTimeBy(1_000); runCurrent()
        assertTrue("offline, New queue empties the copy", saves.last().isEmpty)
        coordinator.close()
    }

    /** Online at start (no lookup), offline later with the engine empty: the copy comes back paused, station kept. */
    @Test fun theLocalCopyIsRestoredPausedWhenSegnoGoesOutOfReachLater() = runTest {
        val player = PlaybackController(FakeAudioEngine())
        var online = true
        val saved = LocalQueueCopy(listOf(LocalQueueCopy.Entry("a"), LocalQueueCopy.Entry("b")), 1, 4_000, "st_1", "Jazz")
        val coordinator = QueueSync(player, backgroundScope, loadLocal = { if (online) null else saved })
        advanceTimeBy(2_000); runCurrent()
        assertTrue("online: the live queue shows, nothing restored", player.queue.isEmpty())
        online = false
        assertTrue(coordinator.restoreLocalCopy())
        assertEquals(listOf("a", "b"), player.queue.map { it.songId }); assertEquals(1, player.currentIndex)
        assertFalse(player.isPlaying)
        assertEquals("st_1", coordinator.station)
        assertFalse("not twice", coordinator.restoreLocalCopy())
        coordinator.close()
    }
}
