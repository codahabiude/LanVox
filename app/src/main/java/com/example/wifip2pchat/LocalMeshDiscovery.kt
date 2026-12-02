package com.example.wifip2pchat

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hostless LAN / Wi-Fi / Mobile-Hotspot peer discovery using Android NSD (mDNS).
 *
 * Publishes this device as `_lanvox._tcp.` on [Constants.CHAT_PORT] and discovers
 * other LanVox devices on the same network so peers can chat, share files, and call
 * directly without needing a Wi-Fi Direct Group Owner or central server.
 */
class LocalMeshDiscovery(
    context: Context,
    private val onPeerDiscovered: (peerId: String, peerName: String, hostIp: String, port: Int) -> Unit,
    private val onPeerLost: (peerId: String) -> Unit,
    private val isPeerConnected: (peerId: String) -> Boolean = { ChatServerService.isPeerConnected(it) }
) {
    companion object {
        private const val TAG = "LocalMeshDiscovery"
        private const val RESOLVE_TIMEOUT_MS = 5_000L
        private const val MAX_RETRY_ATTEMPTS = 5
    }

    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var multicastLock: WifiManager.MulticastLock? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    @Volatile private var currentSelfId: String = ""
    @Volatile private var currentSelfName: String = ""

    private var registeredServiceName: String? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var networkChangeToken: (() -> Unit)? = null

    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val isResolving = AtomicBoolean(false)
    private val resolveGeneration = AtomicInteger(0)
    @Volatile private var resolveWatchdogJob: Job? = null

    private val serviceInfoCallbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()
    private val serviceNameToPeerId = ConcurrentHashMap<String, String>()
    private val started = AtomicBoolean(false)
    private val registrationRetryCount = AtomicInteger(0)
    private val discoveryRetryCount = AtomicInteger(0)
    private var regRetryJob: Job? = null
    private var discRetryJob: Job? = null
    private var networkRestartJob: Job? = null

    fun start(selfId: String, selfName: String) {
        val mgr = nsdManager ?: return
        currentSelfId = selfId
        currentSelfName = selfName
        if (!started.compareAndSet(false, true)) return

        NetworkBinder.init(appContext)
        registrationRetryCount.set(0)
        discoveryRetryCount.set(0)
        acquireMulticastLock()
        registerService(mgr, selfId, selfName)
        discoverServices(mgr)

        if (networkChangeToken == null) {
            networkChangeToken = NetworkBinder.addNetworkChangeListener {
                if (!started.get()) return@addNetworkChangeListener
                networkRestartJob?.cancel()
                networkRestartJob = scope.launch {
                    delay(600L)
                    if (started.get()) {
                        Log.d(TAG, "Wi-Fi network changed — restarting NSD advertisement & discovery")
                        restartNsdSession()
                    }
                }
            }
        }
    }

    fun updateSelfName(selfId: String, newName: String) {
        currentSelfId = selfId
        currentSelfName = newName
        if (!started.get()) return
        val mgr = nsdManager ?: return
        try {
            registrationListener?.let { mgr.unregisterService(it) }
        } catch (_: Exception) {}
        registrationListener = null
        registeredServiceName = null
        registrationRetryCount.set(0)
        registerService(mgr, selfId, newName)
    }

    fun stop() {
        if (!started.compareAndSet(true, false)) return
        networkChangeToken?.let { NetworkBinder.removeNetworkChangeListener(it) }
        networkChangeToken = null
        networkRestartJob?.cancel()
        teardownNsdOnly(clearPeerMap = true)
        releaseMulticastLock()
    }

    private fun restartNsdSession() {
        val mgr = nsdManager ?: return
        if (!started.get()) return
        teardownNsdOnly(clearPeerMap = false)
        registrationRetryCount.set(0)
        discoveryRetryCount.set(0)
        if (currentSelfId.isNotBlank()) {
            registerService(mgr, currentSelfId, currentSelfName)
            discoverServices(mgr)
        }
    }

    private fun teardownNsdOnly(clearPeerMap: Boolean) {
        val mgr = nsdManager
        regRetryJob?.cancel()
        discRetryJob?.cancel()
        resolveWatchdogJob?.cancel()
        resolveGeneration.incrementAndGet()
        resolveQueue.clear()
        isResolving.set(false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && mgr != null) {
            serviceInfoCallbacks.values.forEach { cb ->
                try {
                    mgr.unregisterServiceInfoCallback(cb)
                } catch (_: Exception) {}
            }
        }
        serviceInfoCallbacks.clear()

        try {
            discoveryListener?.let { mgr?.stopServiceDiscovery(it) }
        } catch (e: Exception) {
            Log.d(TAG, "stopServiceDiscovery ignored: ${e.message}")
        }
        discoveryListener = null

        try {
            registrationListener?.let { mgr?.unregisterService(it) }
        } catch (e: Exception) {
            Log.d(TAG, "unregisterService ignored: ${e.message}")
        }
        registrationListener = null
        registeredServiceName = null
        if (clearPeerMap) {
            serviceNameToPeerId.clear()
        }
    }

    private fun registerService(mgr: NsdManager, selfId: String, selfName: String) {
        if (!started.get()) return
        val shortId = selfId.replace(":", "").takeLast(8).ifBlank { "node" }
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "LANVOX-$shortId"
            serviceType = Constants.NSD_SERVICE_TYPE
            port = Constants.CHAT_PORT
            setAttribute("id", selfId)
            setAttribute("name", selfName.take(40))
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                registeredServiceName = info.serviceName
                registrationRetryCount.set(0)
                Log.d(TAG, "NSD service registered as ${info.serviceName}")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed ($errorCode)")
                if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) {
                    try { mgr.unregisterService(this) } catch (_: Exception) {}
                }
                scheduleRegistrationRetry(mgr, selfId, selfName)
            }

            override fun onServiceUnregistered(arg0: NsdServiceInfo) {
                Log.d(TAG, "NSD service unregistered")
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregistration failed ($errorCode)")
            }
        }
        registrationListener = listener
        try {
            mgr.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "registerService error: ${e.message}")
            scheduleRegistrationRetry(mgr, selfId, selfName)
        }
    }

    private fun scheduleRegistrationRetry(mgr: NsdManager, selfId: String, selfName: String) {
        if (!started.get()) return
        val attempt = registrationRetryCount.incrementAndGet()
        if (attempt > MAX_RETRY_ATTEMPTS) {
            Log.w(TAG, "NSD registration reached max $MAX_RETRY_ATTEMPTS retries")
            return
        }
        val delayMs = (2_000L + (attempt - 1) * 750L).coerceAtMost(5_000L)
        regRetryJob?.cancel()
        regRetryJob = scope.launch {
            delay(delayMs)
            if (started.get()) {
                Log.d(TAG, "Retrying NSD registration (attempt $attempt/$MAX_RETRY_ATTEMPTS)")
                registerService(mgr, selfId, selfName)
            }
        }
    }

    private fun discoverServices(mgr: NsdManager) {
        if (!started.get()) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                discoveryRetryCount.set(0)
                Log.d(TAG, "NSD discovery started for $regType")
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (service.serviceType != Constants.NSD_SERVICE_TYPE) return
                val ownName = registeredServiceName
                if (ownName != null && service.serviceName == ownName) return
                if (!service.serviceName.startsWith("LANVOX-", ignoreCase = true)) return

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    subscribeServiceInfoCallback(mgr, service)
                } else {
                    resolveQueue.offer(service)
                    drainResolveQueue()
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    serviceInfoCallbacks.remove(service.serviceName)?.let { cb ->
                        try { mgr.unregisterServiceInfoCallback(cb) } catch (_: Exception) {}
                    }
                }
                val peerId = serviceNameToPeerId.remove(service.serviceName)
                if (peerId != null) {
                    if (isPeerConnected(peerId)) {
                        Log.d(TAG, "NSD mDNS lost ${service.serviceName} ($peerId) but TCP socket is still open — keeping peer")
                        serviceNameToPeerId[service.serviceName] = peerId
                    } else {
                        Log.d(TAG, "NSD peer lost: ${service.serviceName} ($peerId)")
                        onPeerLost(peerId)
                    }
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "NSD discovery stopped")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD startDiscovery failed ($errorCode)")
                try { mgr.stopServiceDiscovery(this) } catch (_: Exception) {}
                if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE) {
                    Log.d(TAG, "NSD discovery was already active — stopped before retry")
                }
                scheduleDiscoveryRetry(mgr)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD stopDiscovery failed ($errorCode)")
            }
        }
        discoveryListener = listener
        try {
            mgr.discoverServices(Constants.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.w(TAG, "discoverServices error: ${e.message}")
            scheduleDiscoveryRetry(mgr)
        }
    }

    private fun scheduleDiscoveryRetry(mgr: NsdManager) {
        if (!started.get()) return
        val attempt = discoveryRetryCount.incrementAndGet()
        if (attempt > MAX_RETRY_ATTEMPTS) {
            Log.w(TAG, "NSD discovery reached max $MAX_RETRY_ATTEMPTS retries")
            return
        }
        val delayMs = (2_000L + (attempt - 1) * 750L).coerceAtMost(5_000L)
        discRetryJob?.cancel()
        discRetryJob = scope.launch {
            delay(delayMs)
            if (started.get()) {
                Log.d(TAG, "Retrying NSD discovery (attempt $attempt/$MAX_RETRY_ATTEMPTS)")
                discoverServices(mgr)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun subscribeServiceInfoCallback(mgr: NsdManager, service: NsdServiceInfo) {
        if (!started.get()) return
        if (serviceInfoCallbacks.containsKey(service.serviceName)) return
        val cb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                Log.d(TAG, "ServiceInfoCallback failed for ${service.serviceName}: $errorCode")
                serviceInfoCallbacks.remove(service.serviceName, this)
            }

            override fun onServiceUpdated(resolved: NsdServiceInfo) {
                val hostIp = resolved.hostAddresses.firstOrNull { !it.isLoopbackAddress }?.hostAddress
                handleResolvedServiceInfo(resolved, hostIp)
            }

            override fun onServiceLost() {
                serviceInfoCallbacks.remove(service.serviceName, this)
                val peerId = serviceNameToPeerId.remove(service.serviceName)
                if (peerId != null && !isPeerConnected(peerId)) {
                    Log.d(TAG, "NSD serviceInfoCallback lost $peerId")
                    onPeerLost(peerId)
                } else if (peerId != null) {
                    serviceNameToPeerId[service.serviceName] = peerId
                }
            }

            override fun onServiceInfoCallbackUnregistered() {
                serviceInfoCallbacks.remove(service.serviceName, this)
            }
        }
        serviceInfoCallbacks[service.serviceName] = cb
        try {
            mgr.registerServiceInfoCallback(service, callbackExecutor, cb)
        } catch (e: Exception) {
            serviceInfoCallbacks.remove(service.serviceName, cb)
            Log.w(TAG, "registerServiceInfoCallback error: ${e.message}")
        }
    }

    private fun handleResolvedServiceInfo(resolved: NsdServiceInfo, explicitHostIp: String?) {
        val hostIp = explicitHostIp?.takeIf { it.isNotBlank() }
            ?: @Suppress("DEPRECATION") resolved.host?.hostAddress
        val attrs = resolved.attributes
        val peerId = attrs["id"]?.let { String(it, Charsets.UTF_8) }
            ?.takeIf { it.isNotBlank() }
            ?: resolved.serviceName
        val peerName = attrs["name"]?.let { String(it, Charsets.UTF_8) }
            ?.takeIf { it.isNotBlank() }
            ?: resolved.serviceName

        if (peerId != PeerRegistry.selfId && !hostIp.isNullOrBlank()) {
            serviceNameToPeerId[resolved.serviceName] = peerId
            Log.d(TAG, "Resolved NSD peer $peerName ($peerId) at $hostIp:${resolved.port}")
            onPeerDiscovered(peerId, peerName, hostIp, resolved.port)
        }
    }

    private fun drainResolveQueue() {
        val mgr = nsdManager ?: return
        if (!started.get()) return
        if (!isResolving.compareAndSet(false, true)) return

        val next = resolveQueue.poll()
        if (next == null) {
            isResolving.set(false)
            return
        }

        val gen = resolveGeneration.incrementAndGet()
        resolveWatchdogJob?.cancel()
        resolveWatchdogJob = scope.launch {
            delay(RESOLVE_TIMEOUT_MS)
            if (resolveGeneration.get() == gen && isResolving.compareAndSet(true, false)) {
                Log.w(TAG, "NSD resolveService timed out after ${RESOLVE_TIMEOUT_MS}ms for ${next.serviceName} — moving to next")
                drainResolveQueue()
            }
        }

        try {
            @Suppress("DEPRECATION")
            mgr.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    if (resolveGeneration.get() == gen) {
                        resolveWatchdogJob?.cancel()
                    }
                    Log.d(TAG, "NSD resolve failed for ${serviceInfo.serviceName}: $errorCode")
                    if (resolveGeneration.get() == gen || !isResolving.get()) {
                        isResolving.set(false)
                        drainResolveQueue()
                    }
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    if (resolveGeneration.get() == gen) {
                        resolveWatchdogJob?.cancel()
                    }
                    try {
                        handleResolvedServiceInfo(resolved, null)
                    } catch (e: Exception) {
                        Log.w(TAG, "Error handling resolved NSD peer: ${e.message}")
                    } finally {
                        isResolving.set(false)
                        drainResolveQueue()
                    }
                }
            })
        } catch (e: Exception) {
            if (resolveGeneration.get() == gen) {
                resolveWatchdogJob?.cancel()
            }
            Log.w(TAG, "resolveService exception: ${e.message}")
            isResolving.set(false)
            drainResolveQueue()
        }
    }

    private fun acquireMulticastLock() {
        try {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            multicastLock = wm.createMulticastLock("lanvox:nsd_mesh").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "MulticastLock unavailable: ${e.message}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {}
        multicastLock = null
    }
}
