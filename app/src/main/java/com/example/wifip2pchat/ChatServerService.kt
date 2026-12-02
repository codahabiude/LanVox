package com.example.wifip2pchat

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.*
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.LinkedHashSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Symmetric P2P Mesh node service running on EVERY device (no central host required).
 *
 * Capabilities:
 *  1. Listens on [Constants.SERVER_PORT] (8988) on EVERY device — Group Owner, P2P client,
 *     or standalone Wi-Fi/Hotspot LAN node.
 *  2. Maintains outbound direct peer links bound via [NetworkBinder] to the P2P Group Owner
 *     (when acting as client), other P2P clients directly by IP, and LAN peers discovered via
 *     [LocalMeshDiscovery], with exponential backoff reconnects and heartbeat liveness checks.
 *  3. Routes 1:1 messages directly to the target peer's socket whenever a direct link exists,
 *     queuing messages safely in [PendingMessageQueue] until challenge-response handshakes finish.
 *  4. Deduplicates broadcast/gossip envelopes by [Envelope.msgId] so multi-path mesh
 *     topologies never loop or duplicate messages.
 */
class ChatServerService : Service() {

    enum class SendResult {
        SENT,
        QUEUED,
        BLOCKED,
        FAILED
    }

    companion object {
        private const val TAG = "ChatServerService"
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val SOCKET_SO_TIMEOUT_MS = 12_000
        private const val HEARTBEAT_CHECK_MS = 2_000L
        private const val MAX_SEEN_IDS = 512

        @Volatile
        var running = false
            private set

        /** Fired on the main thread when a message arrives addressed to us or broadcast. */
        var onMessageReceived: ((Envelope) -> Unit)? = null

        /** Fallback handler invoked by [CallListenerService] when UI is not active. */
        var onStandbyMessageReceived: ((Envelope) -> Unit)? = null

        /** Fired on the main thread whenever the count of live mesh peer links changes. */
        var onMeshPeersChanged: (() -> Unit)? = null

        /** Fired on the main thread when a peer completes initial HELLO handshake. */
        var onPeerHandshakeReady: ((String) -> Unit)? = null

        private var serviceInstance: ChatServerService? = null

        fun hasConnectedPeers(): Boolean = serviceInstance?.peers?.isNotEmpty() == true

        fun connectedPeerCount(): Int = serviceInstance?.peers?.size ?: 0

        fun isPeerConnected(peerId: String?): Boolean {
            if (peerId.isNullOrBlank()) return false
            val conn = serviceInstance?.peers?.get(peerId) ?: return false
            return !conn.socket.isClosed
        }

        fun isPeerConnectedByIp(ip: String?): Boolean {
            if (ip.isNullOrBlank()) return false
            return serviceInstance?.peers?.values?.any { it.hostIp == ip && !it.socket.isClosed } == true
        }

        fun localIpForPeer(peerId: String?): String? {
            val inst = serviceInstance ?: return DeviceIdentity.resolveLocalIp()
            if (!peerId.isNullOrBlank()) {
                inst.peers[peerId]?.socket?.localAddress?.hostAddress?.takeIf { it.isNotBlank() }
                    ?.let { return it }
            }
            inst.peers.values.firstOrNull()?.socket?.localAddress?.hostAddress?.takeIf { it.isNotBlank() }
                ?.let { return it }
            return DeviceIdentity.resolveLocalIp(PeerRegistry.ipFor(peerId))
        }

        /** Initiate an outbound direct connection to a peer or P2P Group Owner. */
        fun connectToPeer(
            hostIp: String,
            peerIdHint: String? = null,
            peerNameHint: String? = null,
            isGroupOwnerUplink: Boolean = false,
            transport: String = "p2p"
        ) {
            serviceInstance?.connectToPeerInternal(
                hostIp = hostIp,
                peerIdHint = peerIdHint,
                peerNameHint = peerNameHint,
                isGroupOwnerUplink = isGroupOwnerUplink,
                transport = transport
            )
        }

        /** Cancel active outbound reconnect loops for [peerId]. */
        fun cancelOutbound(peerId: String) {
            serviceInstance?.cancelOutboundInternal(peerId)
        }

        /** Disconnect outbound/all links of a given transport (e.g. on P2P group leave). */
        fun disconnectTransport(transport: String) {
            serviceInstance?.disconnectTransportInternal(transport)
        }

        /** Send a message addressed to one specific peer (returns detailed [SendResult]). */
        fun sendToWithStatus(recipientId: String, payload: String, msgId: String? = null): SendResult =
            serviceInstance?.sendToInternal(recipientId, payload, msgId) ?: SendResult.FAILED

        /** Send a broadcast message to connected peers (returns detailed [SendResult]). */
        fun sendBroadcastWithStatus(payload: String, msgId: String? = null): SendResult =
            serviceInstance?.sendBroadcastInternal(payload, msgId) ?: SendResult.FAILED

        /** Send a message addressed to one specific peer immediately (true only when transmitted now). */
        fun sendTo(recipientId: String, payload: String, msgId: String? = null): Boolean =
            sendToWithStatus(recipientId, payload, msgId) == SendResult.SENT

        /** Send a broadcast message to connected peers immediately (true only when transmitted now). */
        fun sendBroadcast(payload: String, msgId: String? = null): Boolean =
            sendBroadcastWithStatus(payload, msgId) == SendResult.SENT

        /** Trigger immediate flushing of queued messages for [peerId] if key is trusted & ready. */
        fun flushPendingForPeer(peerId: String) {
            serviceInstance?.flushPendingQueueAsync(peerId)
        }

        /** Re-broadcast HELLO with updated [PeerRegistry.selfName] to all connected peers. */
        fun reannounceSelf() {
            serviceInstance?.reannounceSelfInternal()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var serverJob: Job? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkChangeToken: (() -> Unit)? = null
    private val handshakeFailureLimiter = HandshakeFailureLimiter(maxFailures = 3, windowMs = 60_000L)

    private data class OutboundTarget(
        val transport: String,
        val job: Job
    )

    private val peers = ConcurrentHashMap<String, PeerConn>()
    private val pendingIncoming = ConcurrentHashMap<Int, PeerConn>()
    private val activeOutboundTargets = ConcurrentHashMap<String, OutboundTarget>()

    private val seenLock = Any()
    private val seenMsgIds = LinkedHashSet<String>()

    private inner class PeerConn(
        val socket: Socket,
        val writer: OutputStreamWriter,
        val isOutbound: Boolean,
        @Volatile var peerId: String? = null,
        @Volatile var peerName: String = "Unknown",
        @Volatile var hostIp: String? = socket.inetAddress?.hostAddress,
        @Volatile var isGroupOwnerUplink: Boolean = false,
        @Volatile var transport: String = "p2p",
        @Volatile var lastRxMs: Long = System.currentTimeMillis(),
        @Volatile var closedCleanly: Boolean = false,
        val sentHello: AtomicBoolean = AtomicBoolean(false)
    ) {
        private val writeLock = Any()

        fun writeLine(line: String) {
            synchronized(writeLock) {
                writer.write(line)
                writer.flush()
            }
        }
    }

    private val keyxCooldown = ConcurrentHashMap<String, Long>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        CryptoManager.ensureInitialized(applicationContext)
        NetworkBinder.init(applicationContext)
        if (PeerRegistry.selfId == "UNKNOWN") {
            PeerRegistry.selfId = DeviceIdentity.getId(applicationContext)
        }
        if (PeerRegistry.selfName == "This device" || PeerRegistry.selfName.isBlank()) {
            PeerRegistry.selfName = DeviceIdentity.defaultDeviceName(applicationContext)
        }
        running = true
        serviceInstance = this
        Log.d(TAG, "Symmetric mesh node service created (E2EE active)")
        startServer()

        networkChangeToken = NetworkBinder.addNetworkChangeListener {
            scope.launch {
                delay(700L)
                if (!running) return@launch
                val known = PeerRegistry.snapshot()
                if (known.isNotEmpty()) {
                    Log.d(TAG, "Network changed — evaluating ${known.size} known peers for reconnect")
                }
                known.forEach { p ->
                    val ip = p.ipAddress
                    if (!ip.isNullOrBlank() && peers[p.id]?.socket?.isClosed != false && !handshakeFailureLimiter.isBlocked(p.id)) {
                        cancelOutboundInternal(p.id)
                        connectToPeerInternal(ip, p.id, p.name, p.isGroupOwner, p.transport)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        running = false
        networkChangeToken?.let { NetworkBinder.removeNetworkChangeListener(it) }
        networkChangeToken = null
        serviceInstance = null
        closeAll()
        releaseWifiLock()
        scope.cancel()
        super.onDestroy()
        Log.d(TAG, "Symmetric mesh node service destroyed")
    }

    // ======================== Server accept loop ========================

    private fun startServer() {
        serverJob = scope.launch {
            var bound = false
            repeat(12) {
                try {
                    serverSocket = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(Constants.SERVER_PORT))
                    }
                    bound = true
                    return@repeat
                } catch (e: Exception) {
                    Log.w(TAG, "Mesh bind busy (${e.message}) — retrying in 1s")
                    delay(1_000)
                }
            }
            if (!bound) {
                Log.e(TAG, "Could not bind mesh port ${Constants.SERVER_PORT}")
                return@launch
            }
            Log.d(TAG, "Mesh server listening on port ${Constants.SERVER_PORT}")

            while (isActive) {
                val socket = try {
                    serverSocket?.accept() ?: break
                } catch (e: Exception) {
                    if (isActive) Log.e(TAG, "Accept error: ${e.message}")
                    break
                }
                val remoteIp = socket.inetAddress?.hostAddress
                Log.d(TAG, "Incoming mesh connection from $remoteIp")
                launch {
                    handleSocketLoop(
                        socket = socket,
                        initialPeerId = null,
                        initialPeerName = "Peer",
                        hostIp = remoteIp,
                        isGroupOwnerUplink = false,
                        transport = if (remoteIp?.startsWith("192.168.49.") == true) "p2p" else "lan",
                        isOutbound = false
                    )
                }
            }
        }
    }

    // ======================== Outbound direct connects ========================

    private fun connectToPeerInternal(
        hostIp: String,
        peerIdHint: String?,
        peerNameHint: String?,
        isGroupOwnerUplink: Boolean,
        transport: String
    ) {
        if (hostIp.isBlank()) return
        if (!peerIdHint.isNullOrBlank()) {
            if (peerIdHint == PeerRegistry.selfId) return
            val existing = peers[peerIdHint]
            if (existing != null && !existing.socket.isClosed) {
                if (isGroupOwnerUplink) existing.isGroupOwnerUplink = true
                return
            }
        }

        val targetKey = peerIdHint?.takeIf { it.isNotBlank() } ?: hostIp
        if (handshakeFailureLimiter.isBlocked(targetKey)) {
            Log.w(TAG, "Skipping outbound connect to $targetKey: handshake retry limit active")
            return
        }
        if (activeOutboundTargets[targetKey]?.job?.isActive == true) return

        val job = scope.launch {
            var attempt = 0
            while (isActive && running) {
                val resolvedPeer = peerIdHint?.let { PeerRegistry.peerForId(it) }
                if (!peerIdHint.isNullOrBlank()) {
                    if (peers[peerIdHint]?.socket?.isClosed == false) return@launch
                    if (!isGroupOwnerUplink && resolvedPeer == null && attempt > 0) {
                        Log.d(TAG, "Stopping outbound retries for $peerIdHint: removed from PeerRegistry")
                        return@launch
                    }
                }
                if (handshakeFailureLimiter.isBlocked(targetKey)) {
                    Log.w(TAG, "Stopping outbound retries for $targetKey: handshake limit reached")
                    return@launch
                }

                val targetIp = resolvedPeer?.ipAddress?.takeIf { it.isNotBlank() } ?: hostIp
                if (!peerIdHint.isNullOrBlank()) {
                    val prev = ConnectionStateBus.statusFor(peerIdHint)
                    val nextState = if (attempt == 0 && prev?.state != ConnectionStateBus.PeerLinkState.RECONNECTING) {
                        ConnectionStateBus.PeerLinkState.CONNECTING
                    } else {
                        ConnectionStateBus.PeerLinkState.RECONNECTING
                    }
                    ConnectionStateBus.updateState(
                        peerId = peerIdHint,
                        state = nextState,
                        transport = transport,
                        reconnectCount = if (attempt > 0) attempt else prev?.reconnectCount ?: 0
                    )
                }

                val socket = NetworkBinder.createSocket(targetIp)
                try {
                    socket.tcpNoDelay = true
                    socket.keepAlive = true
                    socket.connect(InetSocketAddress(targetIp, Constants.SERVER_PORT), CONNECT_TIMEOUT_MS)
                    Log.d(TAG, "Connected outbound to $targetIp:${Constants.SERVER_PORT} ($transport, attempt=${attempt + 1})")
                    handleSocketLoop(
                        socket = socket,
                        initialPeerId = peerIdHint,
                        initialPeerName = peerNameHint ?: "Peer",
                        hostIp = targetIp,
                        isGroupOwnerUplink = isGroupOwnerUplink,
                        transport = transport,
                        isOutbound = true
                    )
                    // If socket dropped without clean shutdown while peer remains registered, continue loop with backoff
                    if (!isActive || !running) return@launch
                    if (peerIdHint.isNullOrBlank() || (PeerRegistry.peerForId(peerIdHint) == null && !isGroupOwnerUplink)) {
                        return@launch
                    }
                    if (peers[peerIdHint]?.socket?.isClosed == false) {
                        return@launch
                    }
                } catch (e: Exception) {
                    try { socket.close() } catch (_: Exception) {}
                    Log.d(TAG, "Outbound connect attempt ${attempt + 1} to $targetIp failed: ${e.message}")
                    if (!peerIdHint.isNullOrBlank()) {
                        ConnectionStateBus.markReconnecting(peerIdHint, transport, e.message ?: "Unreachable")
                    }
                }

                if (!peerIdHint.isNullOrBlank() && !isGroupOwnerUplink && PeerRegistry.peerForId(peerIdHint) == null) {
                    return@launch
                }
                val backoffMs = ConnectionStateBus.computeReconnectBackoffMs(attempt)
                attempt++
                Log.d(TAG, "Backoff reconnect for $targetKey in ${backoffMs}ms (next attempt #${attempt + 1})")
                delay(backoffMs)
            }
        }
        val entry = OutboundTarget(transport, job)
        activeOutboundTargets[targetKey] = entry
        job.invokeOnCompletion {
            activeOutboundTargets.remove(targetKey, entry)
        }
    }

    private fun cancelOutboundInternal(targetKey: String) {
        activeOutboundTargets.remove(targetKey)?.job?.cancel()
    }

    private suspend fun handleSocketLoop(
        socket: Socket,
        initialPeerId: String?,
        initialPeerName: String,
        hostIp: String?,
        isGroupOwnerUplink: Boolean,
        transport: String,
        isOutbound: Boolean
    ) {
        val conn = try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.soTimeout = SOCKET_SO_TIMEOUT_MS
            PeerConn(
                socket = socket,
                writer = OutputStreamWriter(socket.getOutputStream(), "UTF-8"),
                isOutbound = isOutbound,
                peerId = initialPeerId,
                peerName = initialPeerName,
                hostIp = hostIp,
                isGroupOwnerUplink = isGroupOwnerUplink,
                transport = transport
            )
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
            return
        }

        if (!initialPeerId.isNullOrBlank()) {
            ConnectionStateBus.updateState(initialPeerId, ConnectionStateBus.PeerLinkState.SECURING, transport)
        }

        pendingIncoming[socket.hashCode()] = conn
        var lastPingSentMs = 0L
        val heartbeatJob = scope.launch {
            while (isActive && running && !socket.isClosed) {
                delay(HEARTBEAT_CHECK_MS)
                if (socket.isClosed || !running) break
                val now = System.currentTimeMillis()
                when (HeartbeatEvaluator.evaluate(conn.lastRxMs, lastPingSentMs, now)) {
                    HeartbeatAction.DEAD_TIMEOUT -> {
                        val pid = conn.peerId
                        val idleMs = now - conn.lastRxMs
                        Log.w(TAG, "Heartbeat dead-peer timeout (${idleMs}ms idle) for ${pid ?: conn.hostIp} — closing socket")
                        if (!pid.isNullOrBlank()) {
                            ConnectionStateBus.markReconnecting(pid, conn.transport, "Timed out")
                        }
                        try { socket.close() } catch (_: Exception) {}
                        break
                    }
                    HeartbeatAction.SEND_PING -> {
                        val pid = conn.peerId
                        if (!pid.isNullOrBlank() &&
                            peers[pid] === conn &&
                            CryptoManager.hasPeerKey(applicationContext, pid) &&
                            !CryptoManager.isPeerKeyBlocked(applicationContext, pid)
                        ) {
                            lastPingSentMs = now
                            val pingId = "hb-${UUID.randomUUID().toString().take(6)}"
                            val pingPlain = "${Constants.MSG_TYPE_PING}$pingId|${SystemClock.elapsedRealtime()}"
                            val encrypted = CryptoManager.encryptForPeer(
                                context = applicationContext,
                                peerId = pid,
                                senderId = PeerRegistry.selfId,
                                recipientId = pid,
                                plaintext = pingPlain
                            )
                            if (encrypted != null) {
                                val line = Envelope.build(
                                    senderId = PeerRegistry.selfId,
                                    senderName = PeerRegistry.selfName,
                                    recipientId = pid,
                                    payload = encrypted
                                ) + "\n"
                                try {
                                    conn.writeLine(line)
                                } catch (e: Exception) {
                                    Log.w(TAG, "Heartbeat PING write failed for $pid: ${e.message}")
                                    ConnectionStateBus.markReconnecting(pid, conn.transport, "Send failed")
                                    try { socket.close() } catch (_: Exception) {}
                                    break
                                }
                            }
                        }
                    }
                    HeartbeatAction.OK -> Unit
                }
            }
        }

        try {
            // Issue a fresh random challenge nonce on every connection so the peer proves private key possession.
            sendChallenge(conn)
            val input = socket.getInputStream()
            while (running && !socket.isClosed) {
                val line = try {
                    LineReaderUtil.readLineBounded(input)
                } catch (_: SocketTimeoutException) {
                    val idleMs = System.currentTimeMillis() - conn.lastRxMs
                    if (idleMs >= HeartbeatEvaluator.DEAD_TIMEOUT_MS) {
                        Log.w(TAG, "Read idle timeout (${idleMs}ms) for ${conn.peerId ?: conn.hostIp} — closing")
                        conn.peerId?.let { ConnectionStateBus.markReconnecting(it, conn.transport, "Read timeout") }
                        break
                    }
                    continue
                } catch (e: LineTooLongException) {
                    Log.w(TAG, "Rejected oversized frame from ${conn.peerId ?: conn.hostIp}: ${e.message}")
                    conn.closedCleanly = true
                    conn.peerId?.let { ConnectionStateBus.markFailed(it, conn.transport, "Frame too large") }
                    break
                } ?: break

                conn.lastRxMs = System.currentTimeMillis()
                handleIncomingLine(conn, line)
            }
        } catch (e: Exception) {
            if (running) Log.d(TAG, "Peer socket ended (${conn.peerId ?: conn.hostIp}): ${e.message}")
        } finally {
            heartbeatJob.cancel()
            removeConnection(conn)
        }
    }

    private fun sendChallenge(conn: PeerConn) {
        val chalPayload = CryptoManager.buildChallengePayload()
        val line = Envelope.build(
            senderId = PeerRegistry.selfId,
            senderName = PeerRegistry.selfName,
            recipientId = conn.peerId ?: Constants.RECIPIENT_BROADCAST,
            payload = chalPayload
        ) + "\n"
        try {
            conn.writeLine(line)
        } catch (e: Exception) {
            Log.w(TAG, "CHALLENGE write failed: ${e.message}")
        }
    }

    private fun sendSignedHelloResponse(conn: PeerConn, targetId: String, challengeNonce: String) {
        val localIp = conn.socket.localAddress?.hostAddress
            ?: DeviceIdentity.resolveLocalIp(conn.hostIp)
        if (!localIp.isNullOrBlank()) {
            PeerRegistry.selfIpAddress = localIp
        }
        val verifierId = targetId.ifBlank { conn.peerId.orEmpty() }
        if (verifierId.isBlank()) return
        val selfPubB64 = CryptoManager.getSelfPublicKeyB64(applicationContext)
        val helloPayload = CryptoManager.buildSignedHelloPayload(applicationContext, localIp, selfPubB64, verifierId, challengeNonce)
        val line = Envelope.build(
            senderId = PeerRegistry.selfId,
            senderName = PeerRegistry.selfName,
            recipientId = verifierId,
            payload = helloPayload
        ) + "\n"
        try {
            conn.writeLine(line)
        } catch (e: Exception) {
            Log.w(TAG, "HELLO response write failed: ${e.message}")
        }
    }

    // ======================== Incoming routing & dedup ========================

    private fun handleIncomingLine(conn: PeerConn, raw: String) {
        val env = Envelope.parse(raw)
        if (env == null) {
            Log.w(TAG, "Dropped unencrypted legacy bare line from ${conn.hostIp}")
            return
        }

        if (env.senderId == PeerRegistry.selfId) {
            // Self-loop guard
            return
        }

        if (env.payload == Constants.PAYLOAD_HELLO_REQ) {
            sendChallenge(conn)
            return
        }

        if (env.payload.startsWith(Constants.MSG_TYPE_CHALLENGE)) {
            val nonce = env.payload.removePrefix(Constants.MSG_TYPE_CHALLENGE).trim()
            if (nonce.isNotBlank()) {
                sendSignedHelloResponse(conn, env.senderId, nonce)
            }
            return
        }

        val isForSelf = env.recipientId == PeerRegistry.selfId ||
            env.recipientId == Constants.RECIPIENT_BROADCAST ||
            (env.recipientId == "GO" && PeerRegistry.isSelfGroupOwner)

        if (env.payload.startsWith(Constants.MSG_TYPE_KEYX_CHALLENGE)) {
            if (!isForSelf && env.recipientId.isNotBlank()) {
                forwardToRecipient(env, origin = conn)
                return
            }
            val nonce = env.payload.removePrefix(Constants.MSG_TYPE_KEYX_CHALLENGE).trim()
            if (nonce.isNotBlank() && env.senderId.isNotBlank()) {
                val keyxPayload = CryptoManager.buildSignedKeyxPayload(applicationContext, env.senderId, nonce)
                val line = Envelope.build(
                    senderId = PeerRegistry.selfId,
                    senderName = PeerRegistry.selfName,
                    recipientId = env.senderId,
                    payload = keyxPayload
                ) + "\n"
                try {
                    conn.writeLine(line)
                } catch (e: Exception) {
                    Log.w(TAG, "KEYX response write failed: ${e.message}")
                }
            }
            return
        }

        if (CryptoManager.isHelloPayload(env.payload)) {
            val verified = CryptoManager.verifyAndAcceptSignedHello(applicationContext, env.senderId, env.payload)
            if (verified != null) {
                handshakeFailureLimiter.reset(env.senderId)
                conn.hostIp?.let { handshakeFailureLimiter.reset(it) }
                registerPeer(conn, env.senderId, env.senderName, verified.ip ?: conn.hostIp, verified.pubKeyB64)
            } else {
                val targetKey = env.senderId.ifBlank { conn.peerId ?: conn.hostIp.orEmpty() }
                val limitReached = handshakeFailureLimiter.recordFailureAndCheckBlocked(targetKey)
                Log.w(TAG, "Challenge-response failed in HELLO from $targetKey (limitReached=$limitReached) — closing socket")
                if (limitReached) {
                    conn.closedCleanly = true
                    markHandshakeFailed(targetKey, conn.transport, "Authentication failed")
                } else if (targetKey.isNotBlank()) {
                    ConnectionStateBus.markReconnecting(targetKey, conn.transport, "Retrying handshake")
                }
                try { conn.socket.close() } catch (_: Exception) {}
            }
            return
        }

        if (env.payload.startsWith(Constants.MSG_TYPE_KEYX)) {
            if (!isForSelf && env.recipientId.isNotBlank()) {
                forwardToRecipient(env, origin = conn)
                return
            }
            val verified = CryptoManager.verifyAndAcceptSignedKeyx(applicationContext, env.senderId, env.payload)
            if (verified != null) {
                handshakeFailureLimiter.reset(env.senderId)
                val activePub = CryptoManager.getPeerPublicKeyB64(applicationContext, env.senderId) ?: verified.pubKeyB64
                PeerRegistry.updatePublicKey(env.senderId, activePub)
                if (verified.registrationResult == CryptoManager.KeyRegistrationResult.ADDED ||
                    verified.registrationResult == CryptoManager.KeyRegistrationResult.CHANGED
                ) {
                    broadcastPeerList()
                }
                flushPendingQueueAsync(env.senderId)
            } else {
                val targetKey = env.senderId.ifBlank { conn.peerId ?: conn.hostIp.orEmpty() }
                val limitReached = handshakeFailureLimiter.recordFailureAndCheckBlocked(targetKey)
                Log.w(TAG, "Challenge-response failed in KEYX from $targetKey (limitReached=$limitReached) — closing socket")
                if (limitReached) {
                    conn.closedCleanly = true
                    markHandshakeFailed(targetKey, conn.transport, "Key verification failed")
                } else if (targetKey.isNotBlank()) {
                    ConnectionStateBus.markReconnecting(targetKey, conn.transport, "Retrying key exchange")
                }
                try { conn.socket.close() } catch (_: Exception) {}
            }
            return
        }

        if (env.payload == Constants.PAYLOAD_BYE) {
            conn.closedCleanly = true
            removeConnection(conn)
            return
        }

        if (env.payload.startsWith(Constants.PAYLOAD_PEERS)) {
            val list = PeerRegistry.parsePeersPayload(
                payload = env.payload,
                senderId = env.senderId,
                senderName = env.senderName,
                senderIp = conn.hostIp,
                senderIsGo = conn.isGroupOwnerUplink || PeerRegistry.isSelfGroupOwner.not()
            )
            list.forEach { p ->
                if (!p.publicKeyB64.isNullOrBlank()) {
                    CryptoManager.registerPeerPublicKey(applicationContext, p.id, p.publicKeyB64, isFromThirdPartyBroadcast = true)
                }
            }
            PeerRegistry.mergeFromPeersPayload(list)
            maybeFormDirectPeerMesh(list)
            return
        }

        // Deduplicate broadcast / multi-path mesh messages by msgId
        if (!env.msgId.isNullOrBlank() && !markMessageSeen(env.msgId)) {
            return
        }

        routeEnvelope(env, origin = conn)
    }

    private fun markHandshakeFailed(peerId: String, transport: String, reason: String) {
        if (peerId.isBlank()) return
        ConnectionStateBus.markFailed(peerId, transport, reason)
        cancelOutboundInternal(peerId)
        val failedMsgs = PendingMessageQueue.failAllForPeer(peerId)
        if (failedMsgs.isNotEmpty()) {
            scope.launch {
                val repo = ChatRepository.get(applicationContext)
                failedMsgs.forEach { item ->
                    runCatching {
                        repo.updateOutgoingStatusAndReasonByMessageId(
                            item.threadPeerId,
                            item.msgId,
                            MessageStatus.FAILED,
                            reason
                        )
                    }
                }
            }
        }
    }

    private fun registerPeer(
        conn: PeerConn,
        peerId: String,
        peerName: String,
        peerIp: String?,
        pubKeyB64: String? = null
    ) {
        pendingIncoming.remove(conn.socket.hashCode())
        conn.peerId = peerId
        conn.peerName = peerName.ifBlank { peerId }
        if (!peerIp.isNullOrBlank()) conn.hostIp = peerIp

        val existing = peers[peerId]
        if (existing != null && existing !== conn && !existing.socket.isClosed) {
            // Deterministic tie-breaker on simultaneous dual connections:
            // Keep the GO uplink or the connection opened by the lexicographically smaller peerId.
            val lowerId = PeerRegistry.selfId < peerId
            val existingIsPreferred = (existing.isGroupOwnerUplink && !conn.isGroupOwnerUplink) ||
                (lowerId && existing.isOutbound && !conn.isOutbound) ||
                (!lowerId && !existing.isOutbound && conn.isOutbound)
            if (existingIsPreferred) {
                if (!conn.hostIp.isNullOrBlank()) existing.hostIp = conn.hostIp
                conn.closedCleanly = true
                try { conn.socket.close() } catch (_: Exception) {}
                Log.d(TAG, "Tie-break kept existing socket for $peerId and closed duplicate")
                return
            } else {
                existing.closedCleanly = true
                try { existing.socket.close() } catch (_: Exception) {}
                Log.d(TAG, "Tie-break replaced duplicate socket for $peerId with preferred socket")
            }
        }

        val isNicknameUpdate = existing === conn
        peers[peerId] = conn
        updateWifiLock()

        val resolvedPub = CryptoManager.getPeerPublicKeyB64(applicationContext, peerId) ?: pubKeyB64
        PeerRegistry.upsert(
            PeerRegistry.Peer(
                id = peerId,
                name = conn.peerName,
                isGroupOwner = conn.isGroupOwnerUplink,
                ipAddress = conn.hostIp,
                transport = conn.transport,
                publicKeyB64 = resolvedPub
            )
        )
        if (CryptoManager.isPeerKeyBlocked(applicationContext, peerId)) {
            ConnectionStateBus.markFailed(peerId, conn.transport, "Key changed")
        } else if (CryptoManager.hasPeerKey(applicationContext, peerId)) {
            ConnectionStateBus.markConnected(peerId, conn.transport)
        } else {
            ConnectionStateBus.updateState(peerId, ConnectionStateBus.PeerLinkState.SECURING, conn.transport)
        }

        broadcastPeerList()
        notifyMeshPeersChanged()
        flushPendingQueueAsync(peerId)
        if (!isNicknameUpdate) {
            Handler(Looper.getMainLooper()).post {
                onPeerHandshakeReady?.invoke(peerId)
            }
        }
        Log.d(TAG, "Registered E2EE mesh peer: $peerId (${conn.peerName}, ip=${conn.hostIp}) — active links=${peers.size}")
    }

    private fun maybeFormDirectPeerMesh(discoveredPeers: List<PeerRegistry.Peer>) {
        val selfId = PeerRegistry.selfId
        discoveredPeers.forEach { p ->
            if (p.id != selfId && !p.ipAddress.isNullOrBlank() && peers[p.id]?.socket?.isClosed != false) {
                if (selfId < p.id) {
                    connectToPeerInternal(
                        hostIp = p.ipAddress,
                        peerIdHint = p.id,
                        peerNameHint = p.name,
                        isGroupOwnerUplink = p.isGroupOwner,
                        transport = p.transport
                    )
                } else {
                    // Delayed fallback from higher-id peer if lower-id side fails to reach us within 6s
                    scope.launch {
                        delay(6_000L)
                        if (running && peers[p.id]?.socket?.isClosed != false && !p.ipAddress.isNullOrBlank()) {
                            Log.d(TAG, "Higher-id delayed outbound fallback connecting to ${p.id} (${p.ipAddress})")
                            connectToPeerInternal(
                                hostIp = p.ipAddress,
                                peerIdHint = p.id,
                                peerNameHint = p.name,
                                isGroupOwnerUplink = p.isGroupOwner,
                                transport = p.transport
                            )
                        }
                    }
                }
            }
        }
    }

    private fun routeEnvelope(env: Envelope, origin: PeerConn) {
        if (env.recipientId == Constants.RECIPIENT_BROADCAST) {
            // Relay to any connected peers we have that didn't send it (dedup msgId prevents loops)
            forwardToOtherPeers(env, origin)
            deliverToSelf(env)
        } else if (env.recipientId == PeerRegistry.selfId ||
            (env.recipientId == "GO" && PeerRegistry.isSelfGroupOwner)
        ) {
            deliverToSelf(env)
        } else {
            forwardToRecipient(env, origin)
        }
    }

    private fun forwardToOtherPeers(env: Envelope, origin: PeerConn) {
        val line = Envelope.build(
            senderId = env.senderId,
            senderName = env.senderName,
            recipientId = env.recipientId,
            payload = env.payload,
            msgId = env.msgId
        ) + "\n"
        peers.values.forEach { c ->
            if (c.peerId != null && c.peerId != env.senderId && c !== origin && !c.socket.isClosed) {
                try {
                    c.writeLine(line)
                } catch (e: Exception) {
                    Log.w(TAG, "Mesh forward to ${c.peerId} failed: ${e.message}")
                }
            }
        }
    }

    private fun forwardToRecipient(env: Envelope, origin: PeerConn) {
        val line = Envelope.build(
            senderId = env.senderId,
            senderName = env.senderName,
            recipientId = env.recipientId,
            payload = env.payload,
            msgId = env.msgId
        ) + "\n"
        val direct = peers[env.recipientId]
        if (direct != null && direct !== origin && !direct.socket.isClosed) {
            try {
                direct.writeLine(line)
            } catch (e: Exception) {
                Log.w(TAG, "Forward to ${env.recipientId} failed: ${e.message}")
            }
        } else {
            Log.w(TAG, "Recipient ${env.recipientId} unreachable from this node — dropping")
        }
    }

    private fun deliverToSelf(env: Envelope) {
        val decryptedPayload: String
        when {
            env.payload.startsWith(Constants.MSG_TYPE_E2E_DIRECT) -> {
                val plain = CryptoManager.decryptFromPeer(
                    context = applicationContext,
                    peerId = env.senderId,
                    senderId = env.senderId,
                    recipientId = env.recipientId,
                    cipherPayload = env.payload
                )
                if (plain == null) {
                    Log.w(TAG, "Failed to decrypt E2E1 from ${env.senderId} — triggering KEYX")
                    requestKeyExchange(env.senderId)
                    return
                }
                decryptedPayload = plain
            }
            env.payload.startsWith(Constants.MSG_TYPE_E2E_MULTI) -> {
                val plain = CryptoManager.decryptBroadcast(
                    context = applicationContext,
                    senderId = env.senderId,
                    selfId = PeerRegistry.selfId,
                    cipherPayload = env.payload
                )
                if (plain == null) {
                    Log.w(TAG, "Failed to decrypt E2EM from ${env.senderId} — triggering KEYX")
                    requestKeyExchange(env.senderId)
                    return
                }
                decryptedPayload = plain
            }
            else -> {
                Log.w(TAG, "Dropped unencrypted payload from ${env.senderId}")
                return
            }
        }

        // Handle heartbeat & diagnostics PING/PONG directly so closed-app mode always stays alive
        if (decryptedPayload.startsWith(Constants.MSG_TYPE_PING)) {
            val rawPing = decryptedPayload.removePrefix(Constants.MSG_TYPE_PING)
            sendToInternal(env.senderId, Constants.MSG_TYPE_PONG + rawPing)
            return
        }
        if (decryptedPayload.startsWith(Constants.MSG_TYPE_PONG)) {
            val parts = decryptedPayload.removePrefix(Constants.MSG_TYPE_PONG).split('|', limit = 2)
            if (parts.size == 2) {
                val sentMs = parts[1].trim().toLongOrNull() ?: 0L
                MeshDiagnosticsBus.recordPong(env.senderId, parts[0].trim(), sentMs)
            }
            return
        }

        val cleanEnv = env.copy(payload = decryptedPayload, isEncrypted = true)
        val uiReceiver = onMessageReceived
        if (uiReceiver != null) {
            Handler(Looper.getMainLooper()).post {
                uiReceiver.invoke(cleanEnv)
            }
        } else {
            onStandbyMessageReceived?.invoke(cleanEnv)
        }
    }

    private fun requestKeyExchange(peerId: String) {
        val now = System.currentTimeMillis()
        val last = keyxCooldown[peerId] ?: 0L
        if (now - last < 3_000L) return
        keyxCooldown[peerId] = now
        val chalPayload = CryptoManager.buildKeyxChallengePayload()
        sendToInternal(peerId, chalPayload)
    }

    private fun requestHelloOnSocket(conn: PeerConn, targetId: String) {
        val reqLine = Envelope.build(
            senderId = PeerRegistry.selfId,
            senderName = PeerRegistry.selfName,
            recipientId = targetId,
            payload = Constants.PAYLOAD_HELLO_REQ
        ) + "\n"
        scope.launch {
            try {
                conn.writeLine(reqLine)
            } catch (e: Exception) {
                Log.w(TAG, "HELLO_REQ write failed for $targetId: ${e.message}")
            }
        }
    }

    private fun notifyMeshPeersChanged() {
        Handler(Looper.getMainLooper()).post {
            onMeshPeersChanged?.invoke()
        }
    }

    private fun markMessageSeen(msgId: String): Boolean = synchronized(seenLock) {
        if (seenMsgIds.contains(msgId)) return@synchronized false
        seenMsgIds.add(msgId)
        if (seenMsgIds.size > MAX_SEEN_IDS) {
            val it = seenMsgIds.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            }
        }
        true
    }

    // ======================== Outgoing & queueing ========================

    private fun isWireControlPlaintext(payload: String): Boolean =
        payload.startsWith(Constants.MSG_TYPE_KEYX) ||
            payload.startsWith(Constants.MSG_TYPE_CHALLENGE) ||
            payload.startsWith(Constants.MSG_TYPE_KEYX_CHALLENGE) ||
            payload == Constants.PAYLOAD_HELLO_REQ ||
            CryptoManager.isHelloPayload(payload) ||
            payload == Constants.PAYLOAD_BYE ||
            payload.startsWith(Constants.PAYLOAD_PEERS) ||
            payload.startsWith(Constants.MSG_TYPE_E2E_DIRECT) ||
            payload.startsWith(Constants.MSG_TYPE_E2E_MULTI)

    private fun isQueueableUserPayload(payload: String): Boolean {
        if (isWireControlPlaintext(payload)) return false
        return payload.startsWith(Constants.MSG_TYPE_TEXT) ||
            payload.startsWith(Constants.MSG_TYPE_REPLY) ||
            payload.startsWith(Constants.MSG_TYPE_FILE) ||
            payload.startsWith(Constants.MSG_TYPE_POLL) ||
            payload.startsWith(Constants.MSG_TYPE_POLL_VOTE) ||
            payload.startsWith(Constants.MSG_TYPE_REACT) ||
            payload.startsWith(Constants.MSG_TYPE_PIN) ||
            payload.startsWith(Constants.MSG_TYPE_EDIT) ||
            payload.startsWith(Constants.MSG_TYPE_BUZZ) ||
            payload.startsWith(Constants.MSG_TYPE_TTL)
    }

    private fun flushPendingQueueAsync(peerId: String) {
        if (peerId.isBlank()) return
        scope.launch {
            val repo = ChatRepository.get(applicationContext)
            if (CryptoManager.isPeerKeyBlocked(applicationContext, peerId)) {
                val blockedItems = PendingMessageQueue.failAllForPeer(peerId)
                blockedItems.forEach { item ->
                    runCatching {
                        repo.updateOutgoingStatusAndReasonByMessageId(
                            item.threadPeerId,
                            item.msgId,
                            MessageStatus.FAILED,
                            "Security key changed"
                        )
                    }
                }
                return@launch
            }
            if (!CryptoManager.hasPeerKey(applicationContext, peerId)) return@launch

            val pending = PendingMessageQueue.drainForPeer(peerId)
            if (pending.isEmpty()) return@launch
            Log.d(TAG, "Flushing ${pending.size} queued message(s) after handshake with $peerId")

            pending.forEach { item ->
                val result = if (item.recipientId == Constants.RECIPIENT_BROADCAST) {
                    sendBroadcastInternal(item.payload, item.msgId)
                } else {
                    sendToInternal(item.recipientId, item.payload, item.msgId)
                }
                when (result) {
                    SendResult.SENT -> {
                        runCatching {
                            repo.updateOutgoingStatusAndReasonByMessageId(
                                item.threadPeerId,
                                item.msgId,
                                MessageStatus.SENT,
                                null
                            )
                        }
                    }
                    SendResult.BLOCKED -> {
                        runCatching {
                            repo.updateOutgoingStatusAndReasonByMessageId(
                                item.threadPeerId,
                                item.msgId,
                                MessageStatus.FAILED,
                                "Security key changed"
                            )
                        }
                    }
                    SendResult.FAILED -> {
                        runCatching {
                            repo.updateOutgoingStatusAndReasonByMessageId(
                                item.threadPeerId,
                                item.msgId,
                                MessageStatus.FAILED,
                                "Send failed"
                            )
                        }
                    }
                    SendResult.QUEUED -> {
                        // Already re-enqueued inside sendToInternal/sendBroadcastInternal
                    }
                }
            }
        }
    }

    private fun sendToInternal(recipientId: String, payload: String, explicitMsgId: String? = null): SendResult {
        if (CryptoManager.isPeerKeyBlocked(applicationContext, recipientId)) {
            Log.w(TAG, "sendTo($recipientId) blocked: peer key changed and pending")
            return SendResult.BLOCKED
        }

        val msgId = explicitMsgId?.takeIf { it.isNotBlank() } ?: Envelope.newMessageId()
        val direct = peers[recipientId]?.takeIf { !it.socket.isClosed }
        val relay = direct ?: peers.values.firstOrNull { it.isGroupOwnerUplink && !it.socket.isClosed }
            ?: peers.values.firstOrNull { !it.socket.isClosed }

        if (isWireControlPlaintext(payload)) {
            if (relay == null) return SendResult.FAILED
            markMessageSeen(msgId)
            val line = Envelope.build(
                senderId = PeerRegistry.selfId,
                senderName = PeerRegistry.selfName,
                recipientId = recipientId,
                payload = payload,
                msgId = msgId
            ) + "\n"
            scope.launch {
                try {
                    relay.writeLine(line)
                } catch (e: Exception) {
                    Log.e(TAG, "sendTo control($recipientId) error: ${e.message}")
                }
            }
            return SendResult.SENT
        }

        val encrypted = CryptoManager.encryptForPeer(
            context = applicationContext,
            peerId = recipientId,
            senderId = PeerRegistry.selfId,
            recipientId = recipientId,
            plaintext = payload
        )

        if (encrypted == null || relay == null) {
            if (!isQueueableUserPayload(payload)) {
                if (encrypted == null && relay != null) {
                    requestHelloOnSocket(relay, recipientId)
                    requestKeyExchange(recipientId)
                }
                return SendResult.FAILED
            }

            PendingMessageQueue.enqueue(
                msgId = msgId,
                threadPeerId = recipientId,
                recipientId = recipientId,
                payload = payload
            )
            if (encrypted == null) {
                Log.w(TAG, "Queued $msgId for $recipientId (missing peer key) — triggering HELLO_REQ + KEYX")
                ConnectionStateBus.updateState(recipientId, ConnectionStateBus.PeerLinkState.SECURING, relay?.transport ?: "lan")
                if (relay != null) {
                    requestHelloOnSocket(relay, recipientId)
                    requestKeyExchange(recipientId)
                }
            } else {
                Log.w(TAG, "Queued $msgId for $recipientId (no open link) — triggering reconnect")
                val knownPeer = PeerRegistry.peerForId(recipientId)
                val ip = knownPeer?.ipAddress
                if (!ip.isNullOrBlank()) {
                    connectToPeerInternal(ip, recipientId, knownPeer.name, knownPeer.isGroupOwner, knownPeer.transport)
                }
            }
            return SendResult.QUEUED
        }

        markMessageSeen(msgId)
        val line = Envelope.build(
            senderId = PeerRegistry.selfId,
            senderName = PeerRegistry.selfName,
            recipientId = recipientId,
            payload = encrypted,
            msgId = msgId
        ) + "\n"

        scope.launch {
            try {
                relay.writeLine(line)
            } catch (e: Exception) {
                Log.e(TAG, "sendTo($recipientId) error: ${e.message}")
            }
        }
        return SendResult.SENT
    }

    private fun sendBroadcastInternal(payload: String, explicitMsgId: String? = null): SendResult {
        val msgId = explicitMsgId?.takeIf { it.isNotBlank() } ?: Envelope.newMessageId()
        val targets = peers.values.filter { it.peerId != null && !it.socket.isClosed }

        if (isWireControlPlaintext(payload)) {
            if (targets.isEmpty()) return SendResult.FAILED
            markMessageSeen(msgId)
            val line = Envelope.build(
                senderId = PeerRegistry.selfId,
                senderName = PeerRegistry.selfName,
                recipientId = Constants.RECIPIENT_BROADCAST,
                payload = payload,
                msgId = msgId
            ) + "\n"
            scope.launch {
                targets.forEach { c ->
                    try {
                        c.writeLine(line)
                    } catch (e: Exception) {
                        Log.w(TAG, "broadcast control to ${c.peerId} failed: ${e.message}")
                    }
                }
            }
            return SendResult.SENT
        }

        val candidateIds = (peers.keys + PeerRegistry.snapshot().map { it.id })
            .distinct()
            .filter { it != PeerRegistry.selfId }
        val blockedAny = candidateIds.any { CryptoManager.isPeerKeyBlocked(applicationContext, it) }
        val keyTargets = candidateIds.filter {
            CryptoManager.hasPeerKey(applicationContext, it) && !CryptoManager.isPeerKeyBlocked(applicationContext, it)
        }

        if (blockedAny && keyTargets.isEmpty()) {
            Log.w(TAG, "Broadcast blocked: peer security key changed and pending verification")
            return SendResult.BLOCKED
        }

        if (targets.isEmpty() || keyTargets.isEmpty()) {
            if (!isQueueableUserPayload(payload)) return SendResult.FAILED
            PendingMessageQueue.enqueue(
                msgId = msgId,
                threadPeerId = Constants.GROUP_PEER_ID,
                recipientId = Constants.RECIPIENT_BROADCAST,
                payload = payload
            )
            Log.w(TAG, "Queued group message $msgId (targets=${targets.size}, keys=${keyTargets.size}) — triggering handshake")
            targets.forEach { conn ->
                val pid = conn.peerId ?: return@forEach
                if (!CryptoManager.hasPeerKey(applicationContext, pid)) {
                    ConnectionStateBus.updateState(pid, ConnectionStateBus.PeerLinkState.SECURING, conn.transport)
                    requestHelloOnSocket(conn, pid)
                    requestKeyExchange(pid)
                }
            }
            return SendResult.QUEUED
        }

        val encrypted = CryptoManager.encryptForBroadcast(
            context = applicationContext,
            senderId = PeerRegistry.selfId,
            targetPeerIds = keyTargets,
            plaintext = payload
        ) ?: return SendResult.FAILED

        markMessageSeen(msgId)
        val line = Envelope.build(
            senderId = PeerRegistry.selfId,
            senderName = PeerRegistry.selfName,
            recipientId = Constants.RECIPIENT_BROADCAST,
            payload = encrypted,
            msgId = msgId
        ) + "\n"

        scope.launch {
            targets.forEach { c ->
                try {
                    c.writeLine(line)
                } catch (e: Exception) {
                    Log.w(TAG, "broadcast to ${c.peerId} failed: ${e.message}")
                }
            }
        }
        return SendResult.SENT
    }

    private fun reannounceSelfInternal() {
        scope.launch {
            peers.values.forEach { c ->
                val pid = c.peerId
                if (pid != null && !c.socket.isClosed) {
                    val reqLine = Envelope.build(
                        senderId = PeerRegistry.selfId,
                        senderName = PeerRegistry.selfName,
                        recipientId = pid,
                        payload = Constants.PAYLOAD_HELLO_REQ
                    ) + "\n"
                    try {
                        c.writeLine(reqLine)
                    } catch (_: Exception) {}
                }
            }
            broadcastPeerList()
        }
    }

    /** Push the current known peer list (with direct IPs) to connected peers. */
    private fun broadcastPeerList() {
        val payload = PeerRegistry.buildPeersPayload()
        val line = Envelope.build(
            senderId = PeerRegistry.selfId,
            senderName = PeerRegistry.selfName,
            recipientId = Constants.RECIPIENT_BROADCAST,
            payload = payload
        ) + "\n"
        peers.values.forEach { c ->
            if (c.peerId != null && !c.socket.isClosed) {
                try {
                    c.writeLine(line)
                } catch (e: Exception) {
                    Log.w(TAG, "PEERS broadcast to ${c.peerId} failed: ${e.message}")
                }
            }
        }
    }

    // ======================== WifiLock & cleanup ========================

    private fun updateWifiLock() {
        val shouldHold = running && peers.isNotEmpty()
        if (shouldHold) {
            if (wifiLock?.isHeld == true) return
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                val lock = wifiLock ?: wm.createWifiLock(mode, "lanvox:mesh_session").apply {
                    setReferenceCounted(false)
                }
                lock.acquire()
                wifiLock = lock
                Log.d(TAG, "Acquired WifiLock (peers=${peers.size})")
            } catch (e: Exception) {
                Log.w(TAG, "WifiLock acquire failed: ${e.message}")
            }
        } else {
            releaseWifiLock()
        }
    }

    private fun releaseWifiLock() {
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
                Log.d(TAG, "Released WifiLock")
            }
        } catch (_: Exception) {}
    }

    private fun removeConnection(conn: PeerConn) {
        pendingIncoming.remove(conn.socket.hashCode())
        val id = conn.peerId
        var removed = false
        var scheduleReconnect = false
        if (id != null && peers[id] === conn) {
            peers.remove(id)
            removed = true
            val canReconnect = running &&
                !conn.closedCleanly &&
                !conn.hostIp.isNullOrBlank() &&
                !handshakeFailureLimiter.isBlocked(id)
            if (canReconnect) {
                scheduleReconnect = true
                ConnectionStateBus.markReconnecting(id, conn.transport, "Link dropped")
                Log.d(TAG, "Peer link dropped unexpectedly: $id — keeping entry for backoff reconnect")
            } else {
                PeerRegistry.remove(id)
                ConnectionStateBus.clearPeer(id)
                Log.d(TAG, "Peer link closed: $id — remaining=${peers.size}")
            }
        } else if (!id.isNullOrBlank() && peers[id] == null && !conn.closedCleanly && running) {
            // Failed before registration (e.g. during handshake); let status reflect reconnect if not already Failed
            val curState = ConnectionStateBus.statusFor(id)?.state
            if (curState != ConnectionStateBus.PeerLinkState.FAILED) {
                ConnectionStateBus.markReconnecting(id, conn.transport, "Handshake incomplete")
            }
        }
        try { conn.writer.close() } catch (_: Exception) {}
        try { conn.socket.close() } catch (_: Exception) {}
        updateWifiLock()

        if (scheduleReconnect && id != null) {
            val ip = conn.hostIp
            if (!ip.isNullOrBlank()) {
                connectToPeerInternal(ip, id, conn.peerName, conn.isGroupOwnerUplink, conn.transport)
            }
        }

        if (removed) {
            broadcastPeerList()
            notifyMeshPeersChanged()
        }
    }

    private fun disconnectTransportInternal(transport: String) {
        activeOutboundTargets.entries.forEach { (key, target) ->
            if (target.transport == transport) {
                target.job.cancel()
                activeOutboundTargets.remove(key, target)
            }
        }
        val matching = peers.values.filter { it.transport == transport }
        matching.forEach { conn ->
            conn.closedCleanly = true
            conn.peerId?.let {
                peers.remove(it, conn)
                ConnectionStateBus.clearPeer(it)
            }
            try { conn.writer.close() } catch (_: Exception) {}
            try { conn.socket.close() } catch (_: Exception) {}
        }
        PeerRegistry.removeByTransport(transport)
        updateWifiLock()
        notifyMeshPeersChanged()
    }

    private fun closeAll() {
        activeOutboundTargets.values.forEach { it.job.cancel() }
        activeOutboundTargets.clear()
        peers.values.forEach { c ->
            c.closedCleanly = true
            try { c.writer.close() } catch (_: Exception) {}
            try { c.socket.close() } catch (_: Exception) {}
        }
        peers.clear()
        pendingIncoming.values.forEach { c ->
            c.closedCleanly = true
            try { c.writer.close() } catch (_: Exception) {}
            try { c.socket.close() } catch (_: Exception) {}
        }
        pendingIncoming.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        PeerRegistry.clear()
        ConnectionStateBus.clearAll()
    }
}
