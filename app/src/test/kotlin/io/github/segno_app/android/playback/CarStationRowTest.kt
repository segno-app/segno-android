package io.github.segno_app.android.playback

import io.github.segno_app.core.connect.LiveSnapshot
import io.github.segno_app.core.connect.LiveState
import io.github.segno_app.core.queues.SegnoQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rule 1 of the car's station row: the station this player plays is kept; every other press is `load {stationId}`,
 * which continues that DJ where it stands (BP-CONN-34).
 */
class CarStationRowTest {
    @Test fun theHoldersRunningStationIsKept() {
        assertEquals(CarStationRow.Keep, carStationRow("st_liked", CarLive("q_st", "st_liked", holding = true), hasOwn = true, localStation = null))
    }

    /** Held, but the engine has nothing to hand back: loaded, and Segno continues the DJ where it stands. */
    @Test fun aHolderWithoutAQueueToHandBackLoadsIt() {
        assertEquals(CarStationRow.Start, carStationRow("st_liked", CarLive("q_st", "st_liked", holding = true), hasOwn = false, localStation = null))
    }

    /** Another device plays or left the DJ: `load {stationId}` takes it over at its place (§7.9.5, BP-CONN-34). */
    @Test fun aViewersRunningStationIsLoadedHere() {
        assertEquals("the Mac plays it", CarStationRow.Start,
            carStationRow("st_liked", CarLive("q_st", "st_liked", holding = false), hasOwn = true, localStation = "st_liked"))
    }

    @Test fun anotherStationOrAPlainQueueIsStarted() {
        assertEquals(CarStationRow.Start, carStationRow("st_liked", CarLive("q_st", "st_jazz", holding = true), true, localStation = "st_liked"))
        assertEquals("the stale local copy does not count under Connect", CarStationRow.Start,
            carStationRow("st_liked", CarLive("q_1", null, holding = true), true, localStation = "st_liked"))
        assertEquals("no live queue", CarStationRow.Start, carStationRow("st_liked", CarLive(null, null, holding = false), false, localStation = null))
    }

    /** An old view (GET /live found no answer) is kept only while played here. */
    @Test fun anOldViewIsKeptOnlyWhileHeld() {
        assertEquals(CarStationRow.Start, carStationRow("st_liked", CarLive("q_st", "st_liked", holding = false, fresh = false), true, null))
        assertEquals(CarStationRow.Start, carStationRow("st_liked", CarLive("q_st", "st_liked", holding = true, fresh = false), false, null))
        assertEquals(CarStationRow.Keep, carStationRow("st_liked", CarLive("q_st", "st_liked", holding = true, fresh = false), true, null))
    }

    @Test fun withoutConnectTheLocalRuleStays() {
        assertEquals(CarStationRow.Keep, carStationRow("st_liked", live = null, hasOwn = true, localStation = "st_liked"))
        assertEquals(CarStationRow.Start, carStationRow("st_liked", live = null, hasOwn = true, localStation = "st_jazz"))
        assertEquals(CarStationRow.Start, carStationRow("st_liked", live = null, hasOwn = false, localStation = null))
    }

    // ---- which view decides ----

    private fun queue(id: String, station: String?) = SegnoQueue(id, version = 1, station = station)
    private fun state(q: SegnoQueue?, connected: Boolean = true, catchingUp: Boolean = false, lostAtMs: Long? = null) =
        LiveState(LiveSnapshot(liveQueueId = q?.id, queue = q), connected = connected, catchingUp = catchingUp, lostAtMs = lostAtMs)

    @Test fun aViewIsFreshOnlyOnThisConnectionWithContactAndAgreeingWithTheHeldQueue() {
        val calm = queue("q_st", "st_calm")
        assertTrue(liveFresh(state(calm), heldQueueId = null))
        assertTrue(liveFresh(state(calm), heldQueueId = "q_st"))
        assertFalse("socket closed (screen off, nothing playing)", liveFresh(state(calm, connected = false), null))
        assertFalse("restored from disk", liveFresh(state(calm, catchingUp = true), null))
        assertFalse("contact lost", liveFresh(state(calm, lostAtMs = 5), null))
        assertFalse("this phone holds another queue", liveFresh(state(calm), heldQueueId = "q_1"))
    }

    @Test fun aStaleViewIsReadAgainAndTheAnswerDecides() {
        // The persisted view says Calm; the Mac has since switched to the Jazz DJ.
        val old = CarConnect(state(queue("q_calm", "st_calm"), connected = false), heldQueueId = null)
        val read = LiveSnapshot(liveQueueId = "q_jazz", queue = queue("q_jazz", "st_jazz"))
        assertEquals(CarLive("q_jazz", "st_jazz", holding = false), carLive(old, read))
        assertEquals("Calm is started, Jazz not kept", CarStationRow.Start, carStationRow("st_calm", carLive(old, read), false, null))
        val held = CarConnect(state(queue("q_calm", "st_calm"), connected = false), heldQueueId = "q_jazz")
        assertEquals("the read names the held queue: held", CarLive("q_jazz", "st_jazz", holding = true), carLive(held, read))
    }

    /** No answer in a dead zone: the held station is kept, paused too (Play resumes it here), never loaded. */
    @Test fun withoutAnAnswerTheOldViewKeepsTheHeldQueuePlayingOrPaused() {
        val held = CarConnect(state(queue("q_st", "st_calm"), connected = false), heldQueueId = "q_st")
        assertEquals(CarLive("q_st", "st_calm", holding = true, fresh = false), carLive(held, null))
        assertEquals(CarStationRow.Keep, carStationRow("st_calm", carLive(held, null), true, null))
        val notHeld = CarConnect(state(queue("q_st", "st_calm"), connected = false), heldQueueId = null)
        assertEquals("not held here: started", CarStationRow.Start, carStationRow("st_calm", carLive(notHeld, null), true, null))
        val fresh = CarConnect(state(queue("q_st", "st_calm")), heldQueueId = null)
        assertEquals("a fresh view needs no read", CarLive("q_st", "st_calm", holding = false), carLive(fresh, null))
    }
}
