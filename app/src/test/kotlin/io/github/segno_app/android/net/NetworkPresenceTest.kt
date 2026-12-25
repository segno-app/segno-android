package io.github.segno_app.android.net

import io.github.segno_app.android.net.NetworkPresence.Link
import io.github.segno_app.core.connectivity.NetworkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** NET-1: a VPN with nothing underneath (Tailscale in airplane mode) is no network; over Wi-Fi or mobile data it is. */
class NetworkPresenceTest {
    private val wifi = Link(vpn = false, unmetered = true, cellular = false)
    private val meteredWifi = Link(vpn = false, unmetered = false, cellular = false)
    private val cellular = Link(vpn = false, unmetered = false, cellular = true)
    private val offline = NetworkState(available = false, unmetered = false, cellular = false)

    @Test fun vpnWithoutUnderlyingNetworkIsNoNetwork() {
        val vpn = Link(vpn = true, unmetered = true, cellular = false)
        assertFalse(NetworkPresence.present(vpn, null))
        assertEquals(offline, NetworkPresence.state(vpn, null))
    }

    @Test fun vpnOverWifiIsOnlineAndUnmetered() {
        // The VPN's own flags are ignored: a VPN app may declare itself metered (the VpnService default).
        val vpn = Link(vpn = true, unmetered = false, cellular = false)
        assertTrue(NetworkPresence.present(vpn, wifi))
        assertEquals(NetworkState(available = true, unmetered = true, cellular = false), NetworkPresence.state(vpn, wifi))
    }

    /**
     * Tailscale over Wi-Fi reads as proper Wi-Fi, so a large original
     * streams as the original; only an underlying network the system reports as cellular (or none) gives Opus.
     */
    @Test fun tailscaleOverWifiStreamsTheOriginal() {
        val tailscale = Link(vpn = true, unmetered = false, cellular = false)
        val flac = io.github.segno_app.core.cache.SongFormat("flac", 900)
        fun format(underlying: Link?) = io.github.segno_app.core.cache.CacheFormatPolicy.fetchFormat(NetworkPresence.state(tailscale, underlying), flac)
        assertEquals(io.github.segno_app.core.playback.StreamFormat.RAW, format(wifi))
        assertEquals(io.github.segno_app.core.playback.StreamFormat.OPUS_128, format(cellular))
        assertEquals(io.github.segno_app.core.playback.StreamFormat.OPUS_128, format(null))
    }

    @Test fun vpnOverMobileDataIsOnlineAndMetered() {
        val vpn = Link(vpn = true, unmetered = true, cellular = false)
        assertEquals(NetworkState(available = true, unmetered = false, cellular = true), NetworkPresence.state(vpn, cellular))
    }

    @Test fun vpnOverMeteredWifiStaysMeteredWifi() {
        val vpn = Link(vpn = true, unmetered = true, cellular = false)
        assertEquals(NetworkState(available = true, unmetered = false, cellular = false), NetworkPresence.state(vpn, meteredWifi))
    }

    @Test fun withoutVpnTheDefaultNetworkDecidesAsBefore() {
        assertEquals(NetworkState(available = true, unmetered = true, cellular = false), NetworkPresence.state(wifi, wifi))
        assertEquals(NetworkState(available = true, unmetered = false, cellular = true), NetworkPresence.state(cellular, cellular))
        // The underlying reading lags or differs: the default network still decides when it is not a VPN.
        assertEquals(NetworkState(available = true, unmetered = true, cellular = false), NetworkPresence.state(wifi, null))
        assertEquals(NetworkState(available = true, unmetered = false, cellular = true), NetworkPresence.state(cellular, wifi))
    }

    @Test fun noDefaultNetworkIsNoNetwork() {
        assertFalse(NetworkPresence.present(null, wifi))
        assertEquals(offline, NetworkPresence.state(null, wifi))
        assertEquals(offline, NetworkPresence.state(null, null))
    }
}
