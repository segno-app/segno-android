package io.github.segno_app.core.sync

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Tailscale switch's decision logic with fakes (probe, VPN state, command sender; virtual time is the clock). */
class TailscaleSwitchTest {
    private class Fakes {
        var vpn = false
        var installed = true
        var allowed = true
        var probe: suspend () -> Boolean? = { false }
        var validated = true
        var type = "wifi"
        var network = true
        val sent = mutableListOf<Boolean>()
        val logged = mutableListOf<String>()
        var probes = 0
        fun switch() = TailscaleSwitch(vpnActive = { vpn }, allowed = { allowed }, probe = { probes++; probe() },
            send = { connect -> if (installed) { sent += connect; true } else false },
            validated = { validated }, networkType = { type }, log = { logged += it }, hasNetwork = { network })
    }

    @Test fun withoutTheUsersPermissionNothingIsAskedOrSent() = runTest {
        val f = Fakes().apply { allowed = false }
        val s = f.switch()
        s.ensure(); s.idle()
        assertEquals(emptyList<Boolean>(), f.sent)
        assertEquals(0, f.probes)
    }

    @Test fun reachableServerSendsNoCommand() = runTest {
        val f = Fakes().apply { probe = { true } }
        val s = f.switch()
        s.ensure(); s.idle()
        assertEquals(emptyList<Boolean>(), f.sent)
    }

    @Test fun unreachableServerConnectsThenWaitsForTheVpn() = runTest {
        val f = Fakes()
        val s = f.switch()
        launch { delay(3_000); f.vpn = true }
        s.ensure()
        assertEquals(listOf(true), f.sent)
        // Goes on as soon as the VPN is there (within one poll), not after the whole wait.
        assertTrue(currentTime in 3_000L..3_000L + TailscaleSwitch.POLL_MS)
    }

    @Test fun aProbeWithoutAnswerCountsAsUnreachableAfterOneSecond() = runTest {
        val f = Fakes().apply { probe = { awaitCancellation() } }
        f.switch().ensure()
        assertEquals(listOf(true), f.sent)
        assertEquals("two probes of 1 s each", 2 * TailscaleSwitch.PROBE_MS + TailscaleSwitch.WAIT_MS, currentTime)
    }

    @Test fun aFailingProbeConnects() = runTest {
        val f = Fakes().apply { probe = { throw java.io.IOException("no route") } }
        f.switch().ensure()
        assertEquals(listOf(true), f.sent)
    }

    @Test fun noVpnWithinTenSecondsGoesOnAnyway() = runTest {
        val f = Fakes()
        f.switch().ensure()
        assertEquals(TailscaleSwitch.WAIT_MS, currentTime)
    }

    @Test fun idleDisconnectsOnlyATunnelSegnoTurnedOnAndOnlyOnce() = runTest {
        val f = Fakes()
        val s = f.switch()
        launch { delay(500); f.vpn = true }
        s.ensure()
        s.idle(); s.idle()
        assertEquals(listOf(true, false), f.sent)
    }

    @Test fun aVpnAlreadyActiveIsNeverTouched() = runTest {
        val f = Fakes().apply { vpn = true }
        val s = f.switch()
        s.ensure(); s.idle()
        assertEquals(emptyList<Boolean>(), f.sent)
        assertEquals(0, f.probes)
        assertEquals(0L, currentTime)
    }

    @Test fun idleWithoutAnEnsureSendsNothing() = runTest {
        val f = Fakes()
        f.switch().idle()
        assertEquals(emptyList<Boolean>(), f.sent)
    }

    @Test fun tailscaleMissingDoesNothingAndDoesNotWait() = runTest {
        val f = Fakes().apply { installed = false }
        val s = f.switch()
        s.ensure(); s.idle()
        assertEquals(emptyList<Boolean>(), f.sent)
        assertEquals(0L, currentTime)
    }

    @Test fun noSessionDoesNothing() = runTest {
        val f = Fakes().apply { probe = { null } }
        f.switch().ensure()
        assertEquals(emptyList<Boolean>(), f.sent)
    }

    @Test fun concurrentNeedsSendOneConnect() = runTest {
        val f = Fakes()
        val s = f.switch()
        launch { delay(2_000); f.vpn = true }
        val a = launch { s.ensure() }
        val b = launch { s.ensure() }
        a.join(); b.join()
        assertEquals(listOf(true), f.sent)
        assertEquals("one ensure's two probes", 2, f.probes)
    }


    /** Switching to Wi-Fi turns off a tunnel the app started. */
    @Test fun wifiTurnsOffATunnelSegnoStarted() = runTest {
        val f = Fakes()
        val s = f.switch()
        launch { delay(500); f.vpn = true }
        s.ensure()
        s.wifiBecameDefault()
        assertEquals(listOf(true, false), f.sent)
        s.wifiBecameDefault()
        assertEquals("once only", listOf(true, false), f.sent)
    }

    /** A tunnel the user started (a hotel) is left alone on Wi-Fi. */
    @Test fun wifiLeavesAUserTunnelAlone() = runTest {
        val f = Fakes().apply { vpn = true }
        val s = f.switch()
        s.ensure()
        s.wifiBecameDefault()
        assertEquals(emptyList<Boolean>(), f.sent)
    }

    @Test fun aTunnelSegnoTurnedOnThatWentDownIsForgotten() = runTest {
        // The app's tunnel went down on its own; Segno is reachable directly; the user starts one later.
        val f = Fakes()
        val s = f.switch()
        launch { delay(1_000); f.vpn = true }
        s.ensure()
        f.vpn = false; f.probe = { true }
        s.ensure()
        f.vpn = true
        s.idle()
        assertEquals("only Segno's own connect; the user's tunnel is left alone", listOf(true), f.sent)
    }

    /** One failed probe is not enough; a second one that answers keeps Tailscale off. */
    @Test fun aSecondProbeThatAnswersKeepsTailscaleOff() = runTest {
        val f = Fakes()
        f.probe = { f.probes > 1 }
        f.switch().ensure()
        assertEquals(emptyList<Boolean>(), f.sent)
        assertEquals(2, f.probes)
    }

    /** A network not yet validated (just after a wake or a change) is waited for before the second probe. */
    @Test fun anUnvalidatedNetworkIsWaitedForThenProbedAgain() = runTest {
        val f = Fakes().apply { validated = false }
        f.probe = { f.validated }
        launch { delay(1_200); f.validated = true }
        f.switch().ensure()
        assertEquals(emptyList<Boolean>(), f.sent)
        assertEquals(2, f.probes)
        assertTrue(currentTime in 1_200L..1_200L + TailscaleSwitch.POLL_MS)
    }

    /** Segno really unreachable and the network never validates: still on, after the bounded wait. */
    @Test fun aNetworkThatNeverValidatesSwitchesOnAfterTheBoundedWait() = runTest {
        val f = Fakes().apply { validated = false }
        launch { delay(TailscaleSwitch.VALIDATION_MS + 1_000); f.vpn = true }
        f.switch().ensure()
        assertEquals(listOf(true), f.sent)
        assertEquals(2, f.probes)
        assertTrue(currentTime in TailscaleSwitch.VALIDATION_MS + 1_000..TailscaleSwitch.VALIDATION_MS + 1_000 + TailscaleSwitch.POLL_MS)
    }

    @Test fun aValidatedNetworkIsNotWaitedFor() = runTest {
        val f = Fakes()
        launch { delay(100); f.vpn = true }
        f.switch().ensure()
        assertEquals(listOf(true), f.sent)
        assertTrue(currentTime <= 100 + TailscaleSwitch.POLL_MS)
    }

    /** Each connect or disconnect the app sends gets one line with the reason and the network type. */
    @Test fun eachCommandIsLoggedWithItsReason() = runTest {
        val f = Fakes()
        val s = f.switch()
        launch { delay(500); f.vpn = true }
        s.ensure()
        s.wifiBecameDefault()
        f.vpn = false; f.type = "cellular"
        launch { delay(500); f.vpn = true }
        s.ensure()
        s.idle()
        assertEquals(listOf(
            "tailscale connect: probe failed twice (wifi)",
            "tailscale disconnect: wifi became default (wifi)",
            "tailscale connect: probe failed twice (cellular)",
            "tailscale disconnect: idle (cellular)"), f.logged)
    }

    @Test fun nothingSentNothingLogged() = runTest {
        val f = Fakes().apply { installed = false }
        val s = f.switch()
        s.ensure(); s.idle()
        val g = Fakes().apply { probe = { true } }
        g.switch().apply { ensure(); idle(); wifiBecameDefault() }
        assertEquals(emptyList<String>(), f.logged + g.logged)
    }

    /**
     * The app went idle (deep sleep, UI hidden) while ensure was still probing; the tunnel that ensure turns on
     * a moment later goes off at its end instead of staying on in the background.
     */
    @Test fun anIdleWhileEnsureProbesTurnsTheTunnelOffAtItsEnd() = runTest {
        val f = Fakes().apply { probe = { delay(800); false } } // the connect goes out at 1.6 s
        val s = f.switch()
        launch { delay(500); s.idle() }
        launch { delay(3_000); f.vpn = true }
        s.ensure()
        assertEquals(listOf(true, false), f.sent)
        s.idle()
        assertEquals("off once", listOf(true, false), f.sent)
    }

    /** No default network at all (airplane mode, a dead zone): no connect command. */
    @Test fun noNetworkSendsNoConnect() = runTest {
        val f = Fakes().apply { network = false }
        f.switch().ensure()
        assertEquals(emptyList<Boolean>(), f.sent)
        assertEquals(0, f.probes)
    }

    /** The app back in front while ensure still runs: the idle before is forgotten, the tunnel stays. */
    @Test fun backInFrontWhileEnsureRunsKeepsTheTunnel() = runTest {
        val f = Fakes().apply { probe = { delay(800); false } }
        val s = f.switch()
        launch { delay(500); s.idle() }
        launch { delay(1_000); s.wanted() }
        launch { delay(3_000); f.vpn = true }
        s.ensure()
        assertEquals(listOf(true), f.sent)
    }
}
