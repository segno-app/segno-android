package io.github.segno_app.android.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkMonitorTest {
    /** BAT-2c r1: online is INTERNET without a detected captive portal; VALIDATED is not required (LAN-only Wi-Fi). */
    @Test fun onlineIsInternetWithoutACaptivePortal() {
        assertTrue("internet (validated or not)", NetworkMonitor.usable(internet = true, captivePortal = false))
        assertFalse("captive portal", NetworkMonitor.usable(internet = true, captivePortal = true))
        assertFalse("no internet capability", NetworkMonitor.usable(internet = false, captivePortal = false))
        assertFalse("no internet capability, portal", NetworkMonitor.usable(internet = false, captivePortal = true))
    }
}
