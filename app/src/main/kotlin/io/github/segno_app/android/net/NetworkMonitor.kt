package io.github.segno_app.android.net

import android.content.Context
import android.net.*
import io.github.segno_app.core.connectivity.NetworkState
import io.github.segno_app.core.connectivity.Reachability
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * The process's one network watch (SegnoApp owns it, never closed): one default-network callback and one
 * [UnderlyingNetwork], both on [NetworkPresence.handler], read from callbacks only. Its readings differ on purpose:
 * - [state], [switches], [changes]: the default network as the cache and playback see it (metered flag and transport,
 *   NET-1 under a VPN). LAN reachability deliberately does not depend on VALIDATED (internet access).
 * - [network], [blocked], [onServerNetworkChanged]: the server side's reading (BAT-2c, OF-1b, OF-2), see [usable].
 * - [available], [recovered]: events for "try again now" (plays outbox; screens, sync, Connect, accents).
 */
class NetworkMonitor(
    context: Context,
    /**
     * BAT-2c: runs on another default network or when one becomes usable again (it resets the server backoff), and
     * when the network under a VPN default is handed over.
     */
    private val onServerNetworkChanged: () -> Unit,
    /** The default network became Wi-Fi after a non-Wi-Fi one (a VPN reports its underlying Wi-Fi too). */
    private val onWifiBecameDefault: () -> Unit,
) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    /** NET-1: the underlying network decides whether a VPN counts, and gives its metered flag and transport. */
    private val underlying = UnderlyingNetwork(manager)

    // --- The cache and playback reading (re-read from the system at each callback).
    private fun read(): NetworkState =
        NetworkPresence.state(NetworkPresence.link(manager.getNetworkCapabilities(manager.activeNetwork)), underlying.link)
    /** Identifies the active network and its transports; changes only on a real switch, not on RSSI or bandwidth updates (BAT-1d). */
    private fun readIdentity(): String {
        val network = manager.activeNetwork ?: return "none"
        val caps = manager.getNetworkCapabilities(network)
        val transports = listOf(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.TRANSPORT_ETHERNET,
            NetworkCapabilities.TRANSPORT_VPN).filter { caps?.hasTransport(it) == true }
        return "${network.networkHandle}/$transports"
    }
    @Volatile var identity: String = readIdentity(); private set
    private val mutable = MutableStateFlow(read())
    val state = mutable.asStateFlow()
    /** Every callback, signal and bandwidth updates included. */
    val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** BAT-6: real network switches only ([NetworkSwitch]); emitted before [changes]. */
    val switches = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val switch = NetworkSwitch(identity, mutable.value)
    private fun changed() {
        identity = readIdentity(); mutable.value = read()
        if (switch.update(identity, mutable.value)) switches.tryEmit(Unit)
        changes.tryEmit(Unit)
    }

    // --- The server side's reading (BAT-2c): the default network can carry background requests ([usable]). Not
    // VALIDATED: a Wi-Fi that reaches a LAN server without internet, or a blocked validation probe, must not close the
    // gate for good. A network that is up but unusable is left to the shared backoff. Read once at start, then from the
    // callbacks only.
    private fun usable(caps: NetworkCapabilities?) = caps == null || // unknown counts as online
        usable(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET), caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL))
    @Volatile private var current: Network? = manager.activeNetwork
    @Volatile private var caps: NetworkCapabilities? = current?.let { manager.getNetworkCapabilities(it) }
    /** NET-1: a VPN with no non-VPN network underneath (Tailscale in airplane mode) is no network. */
    private fun present() = NetworkPresence.present(
        current?.let { NetworkPresence.link(caps) ?: NetworkPresence.Link(vpn = false, unmetered = false, cellular = false) },
        underlying.link)
    private var online = present() && usable(caps)
    private val mutableNetwork = MutableStateFlow(level(present(), online))
    /** OF-1b: the reading for the shared state (Reachability), which also tells "no network" from "a network that can't be used". */
    val network = mutableNetwork.asStateFlow()
    private val mutableBlocked = MutableStateFlow(false)
    /**
     * OF-2: Android blocks the default network for the app (Doze, app standby, Battery Saver, Data Saver, the background
     * block). Not a network state: failures meanwhile just don't count (Reachability.blocked).
     */
    val blocked = mutableBlocked.asStateFlow()
    /**
     * OF-2 diagnostics only: the Data Saver state for the app (`RESTRICT_BACKGROUND_STATUS_*`: 1 off, 2 allowed, 3 on).
     * Cached from the network callbacks, so the log line never calls the system under Reachability's lock.
     */
    @Volatile var restrictBackground: Int = manager.restrictBackgroundStatus
        private set
    private fun level(present: Boolean, usable: Boolean) = when {
        !present -> Reachability.Network.NONE
        usable -> Reachability.Network.USABLE
        else -> Reachability.Network.BLOCKED
    }
    private fun update(switched: Boolean) {
        val present = present()
        val was = online
        online = present && usable(caps)
        mutableNetwork.value = level(present, online)
        if (online && (switched || !was)) onServerNetworkChanged()
    }

    // --- Events.
    /** Each default network's `onAvailable` (the plays outbox tries now). */
    val available = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /**
     * PF-2 item 7: [available], and the first VALIDATED of each default network: a network is often "available" before it
     * carries traffic (after airplane mode, behind a VPN); once it is validated, everything waiting tries again at once.
     */
    val recovered = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var validated: Network? = null
    private var onWifi: Boolean? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            changed()
            available.tryEmit(Unit)
            recovered.tryEmit(Unit)
        }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val switched = network != current
            current = network
            caps = capabilities
            restrictBackground = manager.restrictBackgroundStatus
            update(switched)
            changed()
            val wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            if (wifi && onWifi == false) onWifiBecameDefault()
            onWifi = wifi
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && validated != network) {
                validated = network; recovered.tryEmit(Unit)
            }
        }
        override fun onLost(network: Network) {
            if (network == current) {
                current = null
                caps = null
                mutableBlocked.value = false
                update(false)
            }
            changed()
            if (validated == network) validated = null
        }
        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
            // Delivered after onCapabilitiesChanged for a new default network, so [current] is already set.
            restrictBackground = manager.restrictBackgroundStatus
            if (network == current) mutableBlocked.value = blocked
            // `activeNetwork` is null while the default network is blocked for the app (a process started in the
            // background): re-read once it is unblocked, or [state] would stay "no network" until the next callback.
            changed()
        }
    }
    init {
        underlying.start {
            // Under a VPN default the underlay's handover is the real network change (the VPN itself stays).
            update(switched(it, NetworkPresence.link(caps)?.vpn == true))
            if (it.link) changed()
        }
        manager.registerDefaultNetworkCallback(callback, NetworkPresence.handler)
    }

    companion object {
        /** The capability rule (pure, unit-tested): internet, and no captive portal detected. VALIDATED does not matter. */
        fun usable(internet: Boolean, captivePortal: Boolean): Boolean = internet && !captivePortal
        /** Pure, unit-tested: an underlying-network update is a network change when the default is a VPN. */
        fun switched(update: Underlay.Update, activeVpn: Boolean): Boolean = activeVpn && update.handover
    }
}

/**
 * BAT-6: a real network switch is a new active network or transports ([NetworkMonitor.identity], the
 * BAT-1d identity) or a new [NetworkState] (available, metered, cellular: e.g. the network under a VPN handed over
 * from Wi-Fi to mobile data). A capability update of the same network with the same state (signal strength,
 * bandwidth, validation) is not one. Not thread-safe; the monitor calls it on its callback handler.
 */
class NetworkSwitch(private var identity: String, private var state: NetworkState) {
    /** True when [identity] or [state] differs from the last call (or the initial values). */
    fun update(identity: String, state: NetworkState): Boolean {
        val switched = identity != this.identity || state != this.state
        this.identity = identity; this.state = state
        return switched
    }
}
