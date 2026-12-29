package io.github.segno_app.core.connect

import io.github.segno_app.core.connect.InsertUndo.Add
import io.github.segno_app.core.queues.SegnoPlaybackRef
import io.github.segno_app.core.queues.SegnoQueue
import io.github.segno_app.core.queues.SegnoQueueEntry
import org.junit.Assert.*
import org.junit.Test

/** Connect v2 entryId-based add Undo tests. */
class InsertUndoTest {
    private fun entries(vararg songs: String) =
        songs.mapIndexed { i, s -> SegnoQueueEntry("e_$i", s) }

    private fun applied(entries: List<SegnoQueueEntry>, current: Int = 0, id: String = "q_1") =
        Outcome.Applied(
            queue = SegnoQueue(
                id = id,
                entries = entries,
                playback = entries.getOrNull(current)?.let { SegnoPlaybackRef(it.entryId, it.songId, current, 0, "pi_1") },
                version = 2,
            ).hydrate()
        )

    @Test fun theAnswerSaysWhichEntryIdsWereAdded() {
        assertEquals(
            InsertUndo("q_1", listOf("e_3", "e_4")),
            InsertUndo.of(Add.Append, listOf("s_x", "s_y"), applied(entries("s_a", "s_b", "s_c", "s_x", "s_y"))),
        )
        assertEquals(
            "after the current item",
            InsertUndo("q_1", listOf("e_2")),
            InsertUndo.of(Add.PlayNext, listOf("s_x"), applied(entries("s_a", "s_b", "s_x", "s_c"), current = 1)),
        )
        assertEquals(
            "into an empty queue",
            InsertUndo("q_1", listOf("e_0", "e_1")),
            InsertUndo.of(Add.PlayNext, listOf("s_x", "s_y"), applied(entries("s_x", "s_y"))),
        )
        assertEquals(
            InsertUndo("q_1", listOf("e_0")),
            InsertUndo.of(Add.Insert(0), listOf("s_x"), applied(entries("s_x", "s_a"), current = 1)),
        )
        assertEquals(
            "diffing beforeEntryIds captures exact newly created entryIds even for duplicates",
            InsertUndo("q_1", listOf("e_2")),
            InsertUndo.of(Add.Append, listOf("s_a"), applied(entries("s_a", "s_b", "s_a")), beforeEntryIds = setOf("e_0", "e_1")),
        )
    }

    @Test fun noUndoWithoutAnAnswerThatShowsTheSongs() {
        assertNull("not applied", InsertUndo.of(Add.Append, listOf("s_x"), Outcome.Failed(0, null)))
        assertNull("no queue", InsertUndo.of(Add.Append, listOf("s_x"), Outcome.Applied(null, null)))
        assertNull("not where the add put them", InsertUndo.of(Add.Append, listOf("s_x"), applied(entries("s_x", "s_a"))))
        assertNull("outside the list", InsertUndo.of(Add.Insert(5), listOf("s_x"), applied(entries("s_a", "s_x"))))
        assertNull("nothing added", InsertUndo.of(Add.Append, emptyList(), applied(entries("s_a"))))
    }

    private val undoA = InsertUndo("q_1", listOf("e_3"))

    @Test fun anAnsweredAddIsUndoneOnce() {
        val undos = InsertUndos()
        undos.sent(setOf("e1")); undos.answered(setOf("e1"), undoA)
        assertEquals(undoA, undos.take(setOf("e1")))
        assertNull("once", undos.take(setOf("e1")))
    }

    @Test fun anUndoBeforeTheAnswerDoesNothingAndTheLateAnswerDoesNotBringItBack() {
        val undos = InsertUndos()
        undos.sent(setOf("e1"))
        assertNull(undos.take(setOf("e1")))
        undos.answered(setOf("e1"), undoA)
        assertNull(undos.take(setOf("e1")))
    }

    @Test fun aRefusedAddLeavesNothingToUndoAndUnknownIdsFindNothing() {
        val undos = InsertUndos()
        undos.sent(setOf("e1")); undos.answered(setOf("e1"), null)
        assertNull(undos.take(setOf("e1")))
        assertNull(undos.take(setOf("e9")))
    }

    @Test fun onlyTheNewestAddsAreKept() {
        val undos = InsertUndos(max = 2)
        for (i in 1..3) { undos.sent(setOf("e$i")); undos.answered(setOf("e$i"), undoA.copy(entryIds = listOf("e_$i"))) }
        assertNull(undos.take(setOf("e1")))
        assertEquals(listOf("e_3"), undos.take(setOf("e3"))?.entryIds)
    }

    private fun live(id: String?, connected: Boolean = true, catchingUp: Boolean = false, lost: Long? = null) =
        LiveState(
            LiveSnapshot(liveQueueId = id, queue = id?.let { SegnoQueue(it, version = 1) }),
            connected = connected,
            catchingUp = catchingUp,
            lostAtMs = lost,
        )

    @Test fun undoGoesOutOnlyOnACurrentViewOfItsOwnQueue() {
        assertTrue(undoA.sendable(live("q_1"), heldQueueId = null))
        assertTrue(undoA.sendable(live("q_1"), heldQueueId = "q_1"))
        assertFalse(undoA.sendable(live("q_2"), heldQueueId = null))
        assertFalse(undoA.sendable(live("q_1"), heldQueueId = "q_2"))
        assertFalse(undoA.sendable(live("q_1", connected = false), null))
        assertFalse(undoA.sendable(live("q_1", catchingUp = true), null))
        assertFalse(undoA.sendable(live("q_1", lost = 5L), null))
        assertFalse(undoA.sendable(live(null), null))
    }

    @Test fun aReplacingCommandOrTheSessionsEndClearsEveryAdd() {
        val undos = InsertUndos()
        undos.sent(setOf("e1")); undos.answered(setOf("e1"), undoA)
        undos.sent(setOf("e2"))
        undos.clear()
        assertNull(undos.take(setOf("e1")))
        undos.answered(setOf("e2"), undoA)
        assertNull(undos.take(setOf("e2")))
    }

    @Test fun anAnswerShowingAnotherQueueEndsTheAddsOfTheOldOne() {
        val undos = InsertUndos()
        undos.sent(setOf("e1")); undos.answered(setOf("e1"), undoA)
        undos.sent(setOf("e2")); undos.answered(setOf("e2"), undoA.copy(queueId = "q_2"))
        undos.sent(setOf("e3"))
        undos.keepOnly("q_2")
        assertNull(undos.take(setOf("e1")))
        assertEquals("q_2", undos.take(setOf("e2"))?.queueId)
        undos.answered(setOf("e3"), undoA.copy(queueId = "q_2"))
        assertEquals("q_2", undos.take(setOf("e3"))?.queueId)
    }
}
