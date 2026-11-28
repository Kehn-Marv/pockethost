package dev.pockethost.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address

/**
 * Honest network state, derived from the system's default network.
 *
 * "Connected" and "online" are different things: a captive portal or a network without internet
 * access is connected but not validated. PocketHost only reports ONLINE when Android has validated
 * internet access on the default network.
 */
class ConnectivityMonitor(context: Context) {

    enum class Reachability {
        /** Default network has validated internet access. */
        ONLINE,

        /** Connected, but the network requires sign-in (captive portal). */
        CAPTIVE_PORTAL,

        /** Connected, but Android has not validated internet access (yet). */
        LIMITED,

        /** No default network at all. */
        OFFLINE,
    }

    enum class Transport { WIFI, CELLULAR, ETHERNET, VPN, OTHER, NONE }

    data class State(
        val reachability: Reachability = Reachability.OFFLINE,
        val transport: Transport = Transport.NONE,
        /** Additional transports, e.g. VPN layered over Wi-Fi. */
        val vpnActive: Boolean = false,
        val metered: Boolean = false,
        /** IPv4 address on the local network, if any (used for LAN exposure). */
        val lanAddress: String? = null,
        /** IPv4 address on a VPN/overlay interface (Tailscale, WireGuard), if any. */
        val vpnAddress: String? = null,
        /** Increments every time the default network changes (for reconnect triggers). */
        val generation: Long = 0,
        val changedAt: Long = System.currentTimeMillis(),
    ) {
        val isOnline: Boolean get() = reachability == Reachability.ONLINE
    }

    private val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var currentNetwork: Network? = null
    @Volatile private var started = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val changed = currentNetwork != network
            currentNetwork = network
            refresh(network, bumpGeneration = changed)
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh(network, false)

        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = refresh(network, false)

        override fun onLost(network: Network) {
            if (currentNetwork == network) {
                currentNetwork = null
                _state.value = State(generation = _state.value.generation + 1)
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        cm.registerDefaultNetworkCallback(callback)
        cm.activeNetwork?.let { refresh(it, bumpGeneration = true) }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { cm.unregisterNetworkCallback(callback) }
    }

    private fun refresh(network: Network, bumpGeneration: Boolean) {
        val caps = cm.getNetworkCapabilities(network)
        val lp = cm.getLinkProperties(network)
        val reachability = when {
            caps == null -> Reachability.OFFLINE
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) -> Reachability.CAPTIVE_PORTAL
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> Reachability.ONLINE
            else -> Reachability.LIMITED
        }
        val transport = when {
            caps == null -> Transport.NONE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Transport.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Transport.ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Transport.CELLULAR
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> Transport.VPN
            else -> Transport.OTHER
        }
        val vpnActive = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true || anyVpnNetwork()
        val lanAddress = lp?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
            ?.takeIf { transport == Transport.WIFI || transport == Transport.ETHERNET }
        val prev = _state.value
        _state.value = State(
            reachability = reachability,
            transport = transport,
            vpnActive = vpnActive,
            metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false,
            lanAddress = lanAddress,
            vpnAddress = vpnAddress(),
            generation = if (bumpGeneration) prev.generation + 1 else prev.generation,
            changedAt = if (prev.reachability != reachability || prev.transport != transport) System.currentTimeMillis() else prev.changedAt,
        )
    }

    private fun anyVpnNetwork(): Boolean = cm.allNetworks.any {
        cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }

    /** First IPv4 address on a VPN network, e.g. a Tailscale 100.x address. */
    private fun vpnAddress(): String? = cm.allNetworks.asSequence()
        .filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
        .mapNotNull { cm.getLinkProperties(it) }
        .flatMap { it.linkAddresses.asSequence() }
        .map { it.address }
        .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        ?.hostAddress
}
