package io.github.segno_app.core.connect

import io.github.segno_app.core.connect.InsertUndo.Add
import io.github.segno_app.core.queues.SegnoQueue
import io.github.segno_app.core.segno.DeviceInfo
import io.github.segno_app.core.segno.SegnoClient
import io.github.segno_app.core.testing.FakeSegnoServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The add's Undo under Segno Connect: read from the `/live/edit` answer, undone by a guarded remove. */
class InsertUndoTest {
    private fun applied(items: List<String>, current: Int = 0, id: String = "q_1") =
        Outcome.Applied("c_1", SegnoQueue(id, items = items, currentIndex = current, version = 2))

    @Test fun theAnswerSaysWhereEachKindOfAddPutTheSongs() {
        assertEquals(InsertUndo("q_1", listOf(3, 4), listOf("s_x", "s_y")),
            InsertUndo.of(Add.Append, listOf("s_x", "s_y"), applied(listOf("s_a", "s_b", "s_c", "s_x", "s_y"))))
        assertEquals("after the current item", InsertUndo("q_1", listOf(2), listOf("s_x")),
            InsertUndo.of(Add.PlayNext, listOf("s_x"), applied(listOf("s_a", "s_b", "s_x", "s_c"), current = 1)))
        assertEquals("into an empty queue", InsertUndo("q_1", listOf(0, 1), listOf("s_x", "s_y")),
            InsertUndo.of(Add.PlayNext, listOf("s_x", "s_y"), applied(listOf("s_x", "s_y"))))
        assertEquals(InsertUndo("q_1", listOf(0), listOf("s_x")),
            InsertUndo.of(Add.Insert(0), listOf("s_x"), applied(listOf("s_x", "s_a"), current = 1)))
        assertEquals("a duplicate song is still the rows the add made", InsertUndo("q_1", listOf(2), listOf("s_a")),
            InsertUndo.of(Add.Append, listOf("s_a"), applied(listOf("s_a", "s_b", "s_a"))))
    }

    @Test fun noUndoWithoutAnAnswerThatShowsTheSongs() {
        assertNull("not applied", InsertUndo.of(Add.Append, listOf("s_x"), Outcome.Failed("c_1", 0, null)))
        assertNull("no queue", InsertUndo.of(Add.Append, listOf("s_x"), Outcome.Applied("c_1", null)))
        assertNull("not where the add put them", InsertUndo.of(Add.Append, listOf("s_x"), applied(listOf("s_x", "s_a"))))
        assertNull("outside the list", InsertUndo.of(Add.Insert(5), listOf("s_x"), applied(listOf("s_a", "s_x"))))
        assertNull("nothing added", InsertUndo.of(Add.Append, emptyList(), applied(listOf("s_a"))))
    }

    private val device = DeviceInfo(id = "6f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0")
    private fun commands(server: FakeSegnoServer): LiveCommands = runBlocking {
        val http = OkHttpClient()
        val token = SegnoClient(server.baseUrl, null, http).login("synthetic", "synthetic-password", device).token
        LiveCommands(SegnoClient(server.baseUrl, token, http).connectTransport())
    }

    @Test(timeout = 20_000) fun undoRemovesExactlyTheAddedRows() {
        FakeSegnoServer().use { server ->
            val c = commands(server)
            runBlocking {
                val loaded = c.loadSongs(listOf("track-1", "track-2"), index = 1) as Outcome.PlayHere
                val undo = InsertUndo.of(Add.PlayNext, listOf("track-1"), c.playNext(listOf("track-1")))!!
                assertEquals(listOf(2), undo.indices)
                assertTrue(undo.undo(c) is Outcome.Applied)
                val q = server.segnoQueues.queue(loaded.queue.id)!!
                assertEquals(listOf("track-1", "track-2"), q.items)
                assertEquals("the current song stays", 1, q.currentIndex)
            }
        }
    }

    @Test(timeout = 20_000) fun aShiftedQueueRefusesTheUndoAndNothingChanges() {
        FakeSegnoServer().use { server ->
            val c = commands(server)
            runBlocking {
                val loaded = c.loadSongs(listOf("track-1", "track-2"))
                val undo = InsertUndo.of(Add.Append, listOf("track-3"), c.append(listOf("track-3")))!!
                // Another device's edit moved the rows: Segno's guard refuses, the Undo is just gone.
                c.insert(listOf("track-2"), 0)
                val before = server.segnoQueues.queue((loaded as Outcome.PlayHere).queue.id)!!.items
                val refused = undo.undo(c) as Outcome.Failed
                assertEquals("index_mismatch", refused.code)
                assertEquals(before, server.segnoQueues.queue(loaded.queue.id)!!.items)
            }
        }
    }

    private val undoA = InsertUndo("q_1", listOf(3), listOf("s_x"))

    @Test fun anAnsweredAddIsUndoneOnce() {
        val undos = InsertUndos()
        undos.sent(setOf("e1")); undos.answered(setOf("e1"), undoA)
        assertEquals(undoA, undos.take(setOf("e1")))
        assertNull("once", undos.take(setOf("e1")))
    }

    @Test fun anUndoBeforeTheAnswerDoesNothingAndTheLateAnswerDoesNotBringItBack() {
        val undos = InsertUndos()
        undos.sent(setOf("e1"))
        assertNull("no answer yet: quietly nothing", undos.take(setOf("e1")))
        undos.answered(setOf("e1"), undoA)
        assertNull("that add's Undo is over", undos.take(setOf("e1")))
    }

    @Test fun aRefusedAddLeavesNothingToUndoAndUnknownIdsFindNothing() {
        val undos = InsertUndos()
        undos.sent(setOf("e1")); undos.answered(setOf("e1"), null)
        assertNull(undos.take(setOf("e1")))
        assertNull(undos.take(setOf("e9")))
    }

    @Test fun onlyTheNewestAddsAreKept() {
        val undos = InsertUndos(max = 2)
        for (i in 1..3) { undos.sent(setOf("e$i")); undos.answered(setOf("e$i"), undoA.copy(indices = listOf(i))) }
        assertNull("the oldest is gone", undos.take(setOf("e1")))
        assertEquals(listOf(3), undos.take(setOf("e3"))?.indices)
    }

    private fun live(id: String?, connected: Boolean = true, catchingUp: Boolean = false, lost: Long? = null) =
        LiveState(LiveSnapshot(liveQueueId = id, queue = id?.let { SegnoQueue(it, version = 1) }), connected = connected,
            catchingUp = catchingUp, lostAtMs = lost)

    @Test fun undoGoesOutOnlyOnACurrentViewOfItsOwnQueue() {
        assertTrue(undoA.sendable(live("q_1"), heldQueueId = null))
        assertTrue("held here: the same queue", undoA.sendable(live("q_1"), heldQueueId = "q_1"))
        assertFalse("another queue is live", undoA.sendable(live("q_2"), heldQueueId = null))
        // A local load or switch runs ahead of the view; the view still shows the old queue.
        assertFalse("this phone holds another queue by now", undoA.sendable(live("q_1"), heldQueueId = "q_2"))
        assertFalse("not connected", undoA.sendable(live("q_1", connected = false), null))
        assertFalse("catching up", undoA.sendable(live("q_1", catchingUp = true), null))
        assertFalse("stale", undoA.sendable(live("q_1", lost = 5L), null))
        assertFalse("nothing live", undoA.sendable(live(null), null))
    }

    @Test fun aReplacingCommandOrTheSessionsEndClearsEveryAdd() {
        val undos = InsertUndos()
        undos.sent(setOf("e1")); undos.answered(setOf("e1"), undoA)
        undos.sent(setOf("e2"))
        undos.clear()
        assertNull(undos.take(setOf("e1")))
        undos.answered(setOf("e2"), undoA)
        assertNull("an add in flight at the clear stays gone", undos.take(setOf("e2")))
    }

    @Test fun anAnswerShowingAnotherQueueEndsTheAddsOfTheOldOne() {
        val undos = InsertUndos()
        undos.sent(setOf("e1")); undos.answered(setOf("e1"), undoA)
        undos.sent(setOf("e2")); undos.answered(setOf("e2"), undoA.copy(queueId = "q_2"))
        undos.sent(setOf("e3"))
        undos.keepOnly("q_2")
        assertNull("q_1's add is over", undos.take(setOf("e1")))
        assertEquals("q_2", undos.take(setOf("e2"))?.queueId)
        undos.answered(setOf("e3"), undoA.copy(queueId = "q_2"))
        assertEquals("the add in flight stays", "q_2", undos.take(setOf("e3"))?.queueId)
    }
}
