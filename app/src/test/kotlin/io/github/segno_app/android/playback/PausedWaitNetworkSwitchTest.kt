package io.github.segno_app.android.playback

import io.github.segno_app.android.net.NetworkSwitch
import io.github.segno_app.core.connectivity.NetworkState
import io.github.segno_app.core.connectivity.RecoveryPolicy
import io.github.segno_app.core.playback.EngineEvent
import io.github.segno_app.core.playback.FakeAudioEngine
import io.github.segno_app.core.playback.PlaybackController
import io.github.segno_app.core.playback.PlaybackFailure
import io.github.segno_app.core.playback.QueueEntry
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * The service calls `controller.networkChanged()` only on a real network switch
 * ([NetworkSwitch], as PlaybackService wires `NetworkMonitor.switches`), and a paused wait probes only on Play or such a
 * switch. [deliver] is that wiring; [NetworkSwitch] gets the identity and state each callback reads. Virtual time, with the
 * service's own probe loop ([ConnectionProbe.run]).
 */
class PausedWaitNetworkSwitchTest {
    private val wifi = NetworkState(available = true, unmetered = true, cellular = false)
    private val test = TestScope()
    private val now get() = test.testScheduler.currentTime
    private var pings = 0
    private var serverUp = false
    private val engine = FakeAudioEngine()
    private val controller = PlaybackController(engine, nowMs = { now }, recoveryPolicy = RecoveryPolicy())
    private val probe = ConnectionProbe(controller, { ConnectionProbe.Session(TOKEN) { pings++; if (!serverUp) throw java.io.IOException("down") } }, { now })
    private val switch = NetworkSwitch("100/[1]", wifi)
    private var networkChangedCalls = 0
    private fun deliver(identity: String, state: NetworkState = wifi) {
        if (switch.update(identity, state)) { networkChangedCalls++; controller.networkChanged() }
    }
    /** Lets [ms] of virtual time pass with the service's probe loop running (started by [runWithLoop]). */
    private fun pollFor(ms: Long) { test.advanceTimeBy(ms); test.runCurrent() }
    private fun runWithLoop(body: suspend () -> Unit) = test.runTest { backgroundScope.launch { probe.run() }; body() }
    private fun pausedWait() {
        controller.replaceQueue(listOf(QueueEntry("s0", durationMs = 240_000), QueueEntry("s1", durationMs = 240_000)), startsPlaying = false)
        engine.emit(EngineEvent.Failed(engine.current!!.occurrence, PlaybackFailure.Network))
        assertFalse(controller.recovery.waiting!!.autoResume)
    }

    @Test fun signalOnlyUpdatesAreNoSwitch() {
        assertFalse(switch.update("100/[1]", wifi))
        assertTrue(switch.update("101/[1]", wifi))
        assertTrue("A VPN underlay handover changes the state", switch.update("101/[1]", wifi.copy(unmetered = false, cellular = true)))
        assertFalse(switch.update("101/[1]", wifi.copy(unmetered = false, cellular = true)))
    }

    @Test fun aPausedWaitDoesNotProbeOnSignalOnlyChangesAndProbesOnceOnASwitch() = runWithLoop {
        pausedWait()
        pollFor(30 * 60_000L)
        repeat(20) { deliver("100/[1]"); pollFor(1_000) }
        assertEquals(0, pings)
        assertEquals(0, networkChangedCalls)
        deliver("200/[0]")
        pollFor(60 * 60_000L)
        assertEquals("One probe for the switch, none after its failure", 1, pings)
        assertNotNull(controller.recovery.waiting)
        controller.play()
        pollFor(200)
        assertEquals(2, pings)
    }

    @Test fun anAutoResumeWaitKeepsItsTimedProbes() = runWithLoop {
        controller.replaceQueue(listOf(QueueEntry("s0", durationMs = 240_000)), startsPlaying = true)
        engine.emit(EngineEvent.Failed(engine.current!!.occurrence, PlaybackFailure.Network))
        assertTrue(controller.recovery.waiting!!.autoResume)
        pollFor(1_000 + 2_000 + 4_000 + 1)
        assertEquals(3, pings)
    }

    @Test fun signalOnlyChangesDoNotResetTheFr1SilentRounds() = runWithLoop {
        serverUp = true
        controller.replaceQueue(listOf(QueueEntry("s0", durationMs = 240_000), QueueEntry("s1", durationMs = 240_000)), startsPlaying = true)
        repeat(PlaybackController.MAX_SILENT_WAIT_ROUNDS) {
            engine.emit(EngineEvent.Failed(engine.current!!.occurrence, PlaybackFailure.Network))
            deliver("100/[1]") // signal update between rounds
            pollFor(60_000)
        }
        assertEquals(0, networkChangedCalls)
        engine.emit(EngineEvent.Failed(engine.current!!.occurrence, PlaybackFailure.Network))
        assertNull("The rounds ran out: no further wait", controller.recovery.waiting)
        assertEquals(1, controller.currentIndex)
    }

    private companion object { val TOKEN: UUID = UUID.randomUUID() }
}
