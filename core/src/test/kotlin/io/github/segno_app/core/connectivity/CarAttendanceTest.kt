package io.github.segno_app.core.connectivity

import io.github.segno_app.core.connectivity.Reachability.Link
import io.github.segno_app.core.library.CarFallback
import io.github.segno_app.core.model.LibraryError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-015 §9 "Car dead zone": a connected car browser counts as attended, so in a dead zone with the screen off and
 * nothing playing the link turns UNREACHABLE within the failure count and the car switches to the phone's music. Without
 * a car nothing changes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CarAttendanceTest {
    private class Server { var up = true; val probes = mutableListOf<Long>() }

    private fun TestScope.at(ms: Long) { advanceTimeBy(ms - testScheduler.currentTime); runCurrent() }

    private fun TestScope.machine(server: Server, visible: MutableStateFlow<Boolean>, playing: MutableStateFlow<Boolean>,
        car: MutableStateFlow<Boolean>) =
        Reachability(backgroundScope, { testScheduler.currentTime }, {
            server.probes += testScheduler.currentTime
            server.up.also { if (!it) throw LibraryError.Network(java.io.IOException("down")) }
        }, attended = Attendance.flow(backgroundScope, visible, playing, car), visible = visible)

    @Test fun visiblePlayingOrACarBrowsingIsAttended() {
        for (visible in listOf(false, true)) for (playing in listOf(false, true)) for (car in listOf(false, true))
            assertEquals("visible=$visible playing=$playing car=$car", visible || playing || car,
                Attendance.attended(visible, playing, car))
    }

    @Test fun theFlowFollowsTheCarConnecting() = runTest {
        val visible = MutableStateFlow(false); val playing = MutableStateFlow(false); val car = MutableStateFlow(false)
        val attended = Attendance.flow(backgroundScope, visible, playing, car)
        runCurrent()
        assertFalse(attended.value)
        car.value = true; runCurrent()
        assertTrue("the car host connected", attended.value)
        car.value = false; runCurrent()
        assertFalse("the car host left", attended.value)
    }

    @Test fun aCarBrowsingWithTheScreenOffAndNothingPlayingTurnsTheLinkUnreachable() = runTest {
        val server = Server().apply { up = false }
        val visible = MutableStateFlow(false); val playing = MutableStateFlow(false); val car = MutableStateFlow(true)
        val r = machine(server, visible, playing, car)
        at(1_000)
        // The car's first request fails (a stream, a cover): the first failure; its confirming probe 10 s later.
        r.failed()
        at(1_000 + Reachability.CONFIRM_MS)
        assertEquals(Link.UNREACHABLE, r.state.value.link)
        assertTrue("the car switches to the phone's music", CarFallback.browsePhone(r.state.value))
    }

    @Test fun withoutACarAnIdleSegnoCountsNothing() = runTest {
        val server = Server().apply { up = false }
        val visible = MutableStateFlow(false); val playing = MutableStateFlow(false); val car = MutableStateFlow(false)
        val r = machine(server, visible, playing, car)
        at(1_000)
        r.failed()
        at(60_000)
        assertEquals("OF-1b r1: idle, nothing counts", Link.ONLINE, r.state.value.link)
        assertTrue("and no probe runs", server.probes.isEmpty())
    }

    /** No disconnect arrives from Android Auto; a car browses for 5 min after its last request. */
    @Test fun aCarCountsAsBrowsingForFiveMinutesAfterItsLastRequest() = runTest {
        val car = CarBrowsing(backgroundScope, { testScheduler.currentTime })
        assertFalse(car.browsing.value)
        car.request(); runCurrent()
        assertTrue(car.browsing.value)
        at(4 * 60_000L)
        car.request()                                        // a later request moves the window
        at(4 * 60_000L + CarBrowsing.WINDOW_MS - 1)
        assertTrue("within five minutes of the last request", car.browsing.value)
        at(4 * 60_000L + CarBrowsing.WINDOW_MS)
        assertFalse("the car left: no request for five minutes", car.browsing.value)
        car.request(); runCurrent()
        assertTrue("a car coming back browses again", car.browsing.value)
        at(testScheduler.currentTime + CarBrowsing.WINDOW_MS)
        assertFalse(car.browsing.value)
    }
}
