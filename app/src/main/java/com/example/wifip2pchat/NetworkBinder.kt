package com.example.wifip2pchat

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import java.net.Inet4Address
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tracks active local Wi-Fi / Hotspot / Wi-Fi Direct [Network] objects via
 * [ConnectivityManager.NetworkCallback] and creates outbound [Socket] instances bound
 * to the right local network so traffic does not route over mobile data when a
 * LAN or hotspot has no internet access.
 */
object NetworkBinder {

    private const val TAG = "NetworkBinder"

    private data class TrackedNetwork(
        val network: Network,
        val isP2p: Boolean,
        val ipv4Addresses: List<String>
    )

    private val initialized = AtomicBoolean(false)
    private val trackedNetworks = ConcurrentHashMap<Network, TrackedNetwork>()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    var currentNetwork: Network? = null
        private set

    @Volatile
    private var connectivityManager: ConnectivityManager? = null

    private var callback: ConnectivityManager.NetworkCallback? = null

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val cm = try {
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        } catch (e: Exception) {
            Log.w(TAG, "ConnectivityManager unavailable: ${e.message}")
            null
        }
        if (cm == null) {
            Log.w(TAG, "ConnectivityManager null — falling back to unbound sockets")
            return
        }
        connectivityManager = cm

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val changed = recordNetwork(cm, network)
                Log.d(TAG, "Wi-Fi network available: $network (total=${trackedNetworks.size}, changed=$changed)")
                if (changed) notifyNetworkChanged()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val changed = recordNetwork(cm, network, linkProperties)
                if (changed) {
                    Log.d(TAG, "Wi-Fi link properties changed for $network")
                    notifyNetworkChanged()
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val changed = recordNetwork(cm, network, caps = networkCapabilities)
                if (changed) notifyNetworkChanged()
            }

            override fun onLost(network: Network) {
                val removed = trackedNetworks.remove(network) != null
                recomputeCurrentNetwork()
                Log.d(TAG, "Wi-Fi network lost: $network (remaining=${trackedNetworks.size}, current=$currentNetwork)")
                if (removed) notifyNetworkChanged()
            }
        }
        callback = cb

        try {
            cm.registerNetworkCallback(request, cb)
            seedInitialActiveWifi(cm)
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot register Wi-Fi network callback: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "NetworkCallback setup failed: ${e.message}")
        }
    }

    private fun seedInitialActiveWifi(cm: ConnectivityManager) {
        try {
            val active = cm.activeNetwork ?: return
            val caps = cm.getNetworkCapabilities(active) ?: return
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                recordNetwork(cm, active, caps = caps)
            }
        } catch (_: Exception) {}
    }

    private fun recordNetwork(
        cm: ConnectivityManager,
        network: Network,
        explicitLinkProps: LinkProperties? = null,
        caps: NetworkCapabilities? = null
    ): Boolean {
        val prevCurrent = currentNetwork
        val prevEntry = trackedNetworks[network]
        val lp = explicitLinkProps ?: runCatching { cm.getLinkProperties(network) }.getOrNull()
        val resolvedCaps = caps ?: runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
        val ipv4s = lp?.linkAddresses
            ?.mapNotNull { (it.address as? Inet4Address)?.hostAddress }
            ?.filter { it.isNotBlank() }
            ?: emptyList()
        val iface = lp?.interfaceName.orEmpty()
        val isP2p = (resolvedCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_WIFI_P2P) == true) ||
            iface.contains("p2p", ignoreCase = true) ||
            ipv4s.any { it.startsWith("192.168.49.") }
        val updated = TrackedNetwork(network = network, isP2p = isP2p, ipv4Addresses = ipv4s)
        trackedNetworks[network] = updated
        recomputeCurrentNetwork()
        return prevCurrent != currentNetwork || prevEntry?.ipv4Addresses != updated.ipv4Addresses
    }

    private fun recomputeCurrentNetwork() {
        val values = trackedNetworks.values.toList()
        currentNetwork = values.firstOrNull { !it.isP2p }?.network
            ?: values.firstOrNull()?.network
    }

    /**
     * Picks the best local [Network] for connecting to [targetHostIp]:
     * 1) If a tracked network shares the target's /24 IPv4 prefix, prefer it.
     * 2) If [targetHostIp] is a Wi-Fi Direct 192.168.49.x address, prefer a P2P network if tracked;
     *    if only a different-subnet STA Wi-Fi network is known, return null so plain Socket() routes
     *    through the local P2P interface instead of forcing wlan0.
     * 3) Otherwise return [currentNetwork].
     */
    fun networkForHost(targetHostIp: String? = null): Network? {
        val entries = trackedNetworks.values.toList()
        if (entries.isEmpty()) return currentNetwork
        if (!targetHostIp.isNullOrBlank()) {
            val targetPrefix = ipv4Prefix24(targetHostIp)
            if (targetPrefix != null) {
                entries.firstOrNull { entry ->
                    entry.ipv4Addresses.any { ipv4Prefix24(it) == targetPrefix }
                }?.let { return it.network }
            }
            if (targetHostIp.startsWith("192.168.49.")) {
                return entries.firstOrNull { it.isP2p }?.network
            }
        }
        return currentNetwork
    }

    /**
     * Opens an unbound TCP [Socket] routed through the tracked Wi-Fi/P2P [Network.getSocketFactory],
     * falling back safely to an ordinary `Socket()` if no local network is tracked or binding fails.
     */
    fun createSocket(targetHostIp: String? = null): Socket {
        val net = networkForHost(targetHostIp) ?: return Socket()
        return try {
            net.socketFactory.createSocket()
        } catch (e: Exception) {
            Log.w(TAG, "SocketFactory failed on $net (${e.message}) — falling back to plain Socket()")
            Socket()
        }
    }

    fun addNetworkChangeListener(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return listener
    }

    fun removeNetworkChangeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyNetworkChanged() {
        listeners.forEach { cb ->
            runCatching { cb() }
        }
    }

    private fun ipv4Prefix24(ip: String): String? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        return "${parts[0]}.${parts[1]}.${parts[2]}."
    }
}
