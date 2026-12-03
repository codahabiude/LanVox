package com.example.wifip2pchat

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.SessionDescription
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.SecretKey

/**
 * Foreground service (`foregroundServiceType="microphone"`) that hosts the
 * WebRTC P2P audio stack for stable background voice streaming over Wi-Fi Direct.
 *
 * Key architecture:
 *  - Uses [WebRtcAudioCallManager] (`org.webrtc.PeerConnection`, `JavaAudioDeviceModule`,
 *    hardware AEC/NS/AGC, Opus RTP/SRTP transport & NetEQ adaptive jitter buffer)
 *  - Exchanges WebRTC SDP Offer/Answer and ICE candidates as newline-delimited JSON
 *    over a dedicated TCP signaling link on [Constants.AUDIO_PORT]
 *  - Holds [PowerManager.PARTIAL_WAKE_LOCK] and a high-perf / low-latency [WifiManager.WifiLock]
 *    so WebRTC audio keeps streaming cleanly when the screen locks or app is backgrounded
 *  - Exposes an ongoing call notification with return-to-call tap target, Mute/Unmute,
 *    and End Call actions synchronized with [CallSessionBus]
 */
class AudioCallService : Service(), WebRtcAudioCallManager.Listener {

    companion object {
        private const val TAG = "AudioCallService"
        private const val NOTIFICATION_ID = 2001
        private const val CHANNEL_ID = "audio_call_channel"

        const val EXTRA_IS_GROUP_OWNER = "extra_is_group_owner"
        const val EXTRA_HOST_ADDRESS = "extra_host_address"
        const val EXTRA_NOTIFY_CALL_BUS = "extra_notify_call_bus"
        const val EXTRA_PEER_ID = "extra_peer_id"
        const val EXTRA_PEER_NAME = "extra_peer_name"
        const val EXTRA_USE_WEBRTC_VIDEO = "extra_use_webrtc_video"

        private const val ACTION_TOGGLE_MUTE = "com.example.lanvox.ACTION_CALL_TOGGLE_MUTE"
        private const val ACTION_END_CALL = "com.example.lanvox.ACTION_CALL_END"
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L

        @Volatile
        var isRunning = false
            private set

        @Volatile
        var isMuted = false
            private set

        private var instance: AudioCallService? = null

        @Volatile
        private var pendingLocalSink: org.webrtc.VideoSink? = null

        @Volatile
        private var pendingRemoteSink: org.webrtc.VideoSink? = null

        fun isWebRtcVideoActive(): Boolean = instance?.useWebRtcVideo == true

        fun attachVideoRenderers(
            localSink: org.webrtc.VideoSink?,
            remoteSink: org.webrtc.VideoSink?
        ) {
            pendingLocalSink = localSink
            pendingRemoteSink = remoteSink
            instance?.webRtcManager?.attachVideoSinks(localSink, remoteSink)
        }

        fun switchVideoCamera() {
            instance?.webRtcManager?.switchCamera()
        }

        fun setMuted(muted: Boolean) {
            isMuted = muted
            CallSessionBus.notifyMuteChanged(muted)
            instance?.onMuteUpdated(muted)
        }

        fun endCall() {
            instance?.endCallInternal(notifyBus = false, sendBye = true, reason = "Call ended")
        }

        fun startAsGroupOwner(notifyBus: Boolean = true) {
            instance?.startSessionInternal(
                isGroupOwner = true,
                hostAddress = null,
                notifyBus = notifyBus,
                peerId = null,
                peerName = null,
                webrtcVideo = false
            )
        }

        fun connectToGroupOwner(hostAddress: String, notifyBus: Boolean = true) {
            instance?.startSessionInternal(
                isGroupOwner = false,
                hostAddress = hostAddress,
                notifyBus = notifyBus,
                peerId = null,
                peerName = null,
                webrtcVideo = false
            )
        }

        internal fun establishAuthenticatedAudioChannel(
            context: android.content.Context,
            conn: Socket,
            expectedPeerId: String,
            expectedIp: String? = PeerRegistry.ipFor(expectedPeerId)
        ): CryptoManager.DirectionalCallKeys {
            require(expectedPeerId.isNotBlank() && expectedPeerId != PeerRegistry.selfId) {
                "Invalid intended peer for audio call"
            }
            if (CryptoManager.isPeerKeyBlocked(context, expectedPeerId)) {
                throw SecurityException("Peer identity key changed and is blocked")
            }
            if (!CryptoManager.hasPeerKey(context, expectedPeerId)) {
                throw SecurityException("Missing saved identity key for $expectedPeerId")
            }
            val remoteIp = conn.inetAddress?.hostAddress
            if (!expectedIp.isNullOrBlank() && remoteIp != null && remoteIp != expectedIp) {
                throw SecurityException("Rejected audio connection from unexpected IP $remoteIp (expected $expectedIp)")
            }

            conn.soTimeout = 10_000
            try {
                val writer = BufferedWriter(OutputStreamWriter(conn.getOutputStream(), Charsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(conn.getInputStream(), Charsets.UTF_8))
                val ephKp = CryptoManager.generateEcP256KeyPair()
                val selfPub = ephKp.public.encoded
                val myNonce = CryptoManager.generateRandomNonce()

                writer.write(
                    JSONObject()
                        .put("type", "ecdh")
                        .put("peerId", PeerRegistry.selfId)
                        .put("pub", CryptoManager.b64UrlEncode(selfPub))
                        .put("nonce", myNonce)
                        .toString()
                )
                writer.newLine()
                writer.flush()

                val hsLine = reader.readLine()
                    ?: throw IllegalStateException("Peer closed socket during audio ECDH handshake")
                val hsJson = JSONObject(hsLine)
                require(hsJson.optString("type") == "ecdh") { "Unexpected audio signaling handshake" }
                val remotePeerId = hsJson.optString("peerId").trim()
                if (remotePeerId != expectedPeerId) {
                    throw SecurityException("Rejected audio peer $remotePeerId (expected $expectedPeerId)")
                }
                val remoteNonce = hsJson.optString("nonce").trim()
                require(remoteNonce.isNotBlank() && remoteNonce != myNonce) { "Invalid peer nonce" }
                val remotePubBytes = CryptoManager.b64UrlDecode(hsJson.getString("pub"))
                val remoteEphPub = CryptoManager.decodeEcPublicKey(remotePubBytes)

                val authSig = CryptoManager.signCallHandshake(
                    context = context,
                    channelPurpose = "AUDIO_CALL",
                    verifierId = expectedPeerId,
                    verifierNonce = remoteNonce,
                    responderNonce = myNonce,
                    selfEphPub = selfPub,
                    peerEphPub = remoteEphPub.encoded
                ) ?: throw SecurityException("Unable to sign audio call handshake")

                writer.write(
                    JSONObject()
                        .put("type", "ecdh_auth")
                        .put("sig", authSig)
                        .toString()
                )
                writer.newLine()
                writer.flush()

                val authLine = reader.readLine()
                    ?: throw IllegalStateException("Peer closed socket before completing audio auth")
                val authJson = JSONObject(authLine)
                require(authJson.optString("type") == "ecdh_auth") { "Missing audio auth confirmation" }
                val remoteSigB64 = authJson.optString("sig").trim()
                val verified = CryptoManager.verifyCallHandshake(
                    context = context,
                    channelPurpose = "AUDIO_CALL",
                    signerId = expectedPeerId,
                    verifierNonce = myNonce,
                    responderNonce = remoteNonce,
                    signerEphPub = remoteEphPub.encoded,
                    verifierEphPub = selfPub,
                    sigB64 = remoteSigB64
                )
                if (!verified) {
                    throw SecurityException("Audio call peer authentication failed for $expectedPeerId")
                }

                val ephSecret = CryptoManager.computeEcdhSecret(ephKp.private, remoteEphPub)
                return CryptoManager.deriveAudioSignalingSessionKeys(
                    context = context,
                    peerId = expectedPeerId,
                    ephSecret = ephSecret,
                    ephPubA = selfPub,
                    ephPubB = remoteEphPub.encoded
                )
            } finally {
                runCatching { conn.soTimeout = 0 }
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionStarted = AtomicBoolean(false)
    private val terminating = AtomicBoolean(false)
    private val signalWriteLock = Any()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var signalingSocket: Socket? = null
    @Volatile private var signalWriter: BufferedWriter? = null
    @Volatile private var sendSignalingKey: SecretKey? = null
    @Volatile private var recvSignalingKey: SecretKey? = null
    private val outSignalSeq = AtomicLong(0L)
    private val lastInSignalSeq = AtomicLong(0L)
    private val pendingOutgoingSignals = mutableListOf<String>()

    private var webRtcManager: WebRtcAudioCallManager? = null
    private var connectJob: Job? = null
    private var readJob: Job? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile private var notifyCallBus = true
    @Volatile private var useWebRtcVideo = false
    @Volatile private var isGroupOwnerRole = false
    @Volatile private var peerId: String? = null
    @Volatile private var peerName: String = "Peer"
    @Volatile private var isWebRtcConnected = false
    @Volatile private var isReconnecting = false
    @Volatile private var connectedSinceMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NetworkBinder.init(applicationContext)
        isRunning = true
        isMuted = false
        terminating.set(false)
        instance = this
        createNotificationChannel()

        val hasMicPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasMicPermission) {
            Log.e(TAG, "RECORD_AUDIO permission missing — stopping AudioCallService")
            CallSessionBus.notifyEnded("Microphone permission required")
            stopSelf()
            return
        }

        try {
            val notification = buildNotification(getString(R.string.call_notif_connecting))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (se: SecurityException) {
            Log.e(TAG, "Cannot start microphone foreground service: ${se.message}")
            CallSessionBus.notifyEnded("Microphone permission denied")
            stopSelf()
            return
        }

        acquireBackgroundLocks()
        Log.d(TAG, "WebRTC AudioCallService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_MUTE -> {
                setMuted(!isMuted)
                return START_NOT_STICKY
            }
            ACTION_END_CALL -> {
                val hangupType = if (useWebRtcVideo || !notifyCallBus) Constants.CALL_TYPE_VIDEO else Constants.CALL_TYPE_AUDIO
                val hangupPayload = Constants.MSG_TYPE_CALL_END + hangupType
                if (!MainActivity.sendControlToPeerStatic(peerId, hangupPayload)) {
                    CallListenerService.sendControl(hangupPayload, peerId)
                }
                endCallInternal(notifyBus = true, sendBye = true, reason = "Call ended")
                return START_NOT_STICKY
            }
        }

        if (intent != null && intent.hasExtra(EXTRA_IS_GROUP_OWNER)) {
            val isGo = intent.getBooleanExtra(EXTRA_IS_GROUP_OWNER, false)
            val host = intent.getStringExtra(EXTRA_HOST_ADDRESS)
            val notify = intent.getBooleanExtra(EXTRA_NOTIFY_CALL_BUS, true)
            val targetPeerId = intent.getStringExtra(EXTRA_PEER_ID)
            val targetPeerName = intent.getStringExtra(EXTRA_PEER_NAME)
            val webrtcVideo = intent.getBooleanExtra(EXTRA_USE_WEBRTC_VIDEO, false)
            startSessionInternal(isGo, host, notify, targetPeerId, targetPeerName, webrtcVideo)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        isMuted = false
        useWebRtcVideo = false
        pendingLocalSink = null
        pendingRemoteSink = null
        instance = null
        connectJob?.cancel()
        readJob?.cancel()
        webRtcManager?.dispose()
        webRtcManager = null
        closeSignalingSockets()
        releaseBackgroundLocks()
        scope.cancel()
        super.onDestroy()
        Log.d(TAG, "WebRTC AudioCallService destroyed")
    }

    // ======================== Session Lifecycle ========================

    private fun startSessionInternal(
        isGroupOwner: Boolean,
        hostAddress: String?,
        notifyBus: Boolean,
        peerId: String?,
        peerName: String?,
        webrtcVideo: Boolean = false
    ) {
        if (!isRunning) return
        if (!sessionStarted.compareAndSet(false, true)) return

        notifyCallBus = notifyBus
        useWebRtcVideo = webrtcVideo
        isGroupOwnerRole = isGroupOwner
        this.peerId = peerId
        this.peerName = peerName?.takeIf { it.isNotBlank() } ?: "Peer"

        if (peerId.isNullOrBlank() || peerId == PeerRegistry.selfId) {
            Log.e(TAG, "Refusing call: missing intended peer ID")
            if (notifyCallBus) CallSessionBus.notifyEnded("Cannot verify peer identity")
            stopSelf()
            return
        }
        if (CryptoManager.isPeerKeyBlocked(applicationContext, peerId)) {
            Log.e(TAG, "Refusing call: peer key changed and is blocked ($peerId)")
            if (notifyCallBus) CallSessionBus.notifyEnded("Peer identity key changed — verify before calling")
            stopSelf()
            return
        }
        if (!CryptoManager.hasPeerKey(applicationContext, peerId)) {
            Log.e(TAG, "Refusing call: peer $peerId has no saved identity key")
            if (notifyCallBus) CallSessionBus.notifyEnded("Peer has no saved encryption key")
            stopSelf()
            return
        }

        if (webrtcVideo && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (hasCamera) {
                runCatching {
                    startForeground(
                        NOTIFICATION_ID,
                        buildNotification(getString(R.string.call_notif_connecting)),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                    )
                }.onFailure {
                    Log.w(TAG, "Could not promote foreground type to camera+microphone: ${it.message}")
                }
            }
        }

        webRtcManager = WebRtcAudioCallManager(this, this, enableVideo = webrtcVideo).also { mgr ->
            if (webrtcVideo) {
                mgr.attachVideoSinks(pendingLocalSink, pendingRemoteSink)
            }
        }
        refreshNotification()

        if (isGroupOwner) {
            startSignalingServer()
        } else if (!hostAddress.isNullOrBlank()) {
            connectSignalingClient(hostAddress)
        } else {
            Log.e(TAG, "Missing hostAddress for client WebRTC call")
            if (notifyCallBus) CallSessionBus.notifyEnded("Missing peer address")
            stopSelf()
        }
    }

    private fun startSignalingServer() {
        val targetPeerId = peerId ?: return
        connectJob = scope.launch {
            try {
                val srv = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(Constants.AUDIO_PORT))
                }
                serverSocket = srv
                Log.d(TAG, "WebRTC audio signaling server listening on port ${Constants.AUDIO_PORT} for $targetPeerId")
                repeat(10) {
                    if (!isActive || terminating.get()) return@launch
                    val conn = srv.accept()
                    val accepted = try {
                        onSignalingSocketReady(conn)
                        true
                    } catch (e: Exception) {
                        Log.w(TAG, "Rejected unauthorized audio connection from ${conn.inetAddress?.hostAddress}: ${e.message}")
                        try { conn.close() } catch (_: Exception) {}
                        false
                    }
                    if (accepted) return@launch
                }
                endCallInternal(notifyBus = true, sendBye = false, reason = "Peer authentication failed")
            } catch (e: Exception) {
                if (scope.isActive && !terminating.get()) {
                    Log.e(TAG, "GO WebRTC signaling error: ${e.message}")
                    endCallInternal(
                        notifyBus = true,
                        sendBye = false,
                        reason = "Audio connection lost"
                    )
                }
            }
        }
    }

    private fun connectSignalingClient(hostAddress: String) {
        connectJob = scope.launch {
            repeat(30) { attempt ->
                if (!isRunning || terminating.get() || !isActive) return@launch
                try {
                    val conn = NetworkBinder.createSocket(hostAddress)
                    conn.tcpNoDelay = true
                    conn.connect(InetSocketAddress(hostAddress, Constants.AUDIO_PORT), 3_000)
                    Log.d(TAG, "Connected to GO WebRTC signaling at $hostAddress:${Constants.AUDIO_PORT}")
                    try {
                        onSignalingSocketReady(conn)
                    } catch (sec: SecurityException) {
                        try { conn.close() } catch (_: Exception) {}
                        Log.e(TAG, "Audio peer authentication failed: ${sec.message}")
                        endCallInternal(notifyBus = true, sendBye = false, reason = "Peer authentication failed")
                        return@launch
                    }
                    return@launch
                } catch (e: Exception) {
                    Log.d(TAG, "WebRTC signaling connect attempt ${attempt + 1} failed: ${e.message}")
                    delay(1_000)
                }
            }
            Log.e(TAG, "Could not reach peer audio signaling port after 30 attempts")
            endCallInternal(notifyBus = true, sendBye = false, reason = "Peer did not answer")
        }
    }

    private fun onSignalingSocketReady(conn: Socket) {
        val targetPeerId = peerId ?: throw IllegalStateException("Missing target peer ID")
        conn.tcpNoDelay = true
        conn.keepAlive = true
        val keys = establishAuthenticatedAudioChannel(
            context = applicationContext,
            conn = conn,
            expectedPeerId = targetPeerId
        )
        signalingSocket = conn

        val writer = BufferedWriter(OutputStreamWriter(conn.getOutputStream(), Charsets.UTF_8))
        val reader = BufferedReader(InputStreamReader(conn.getInputStream(), Charsets.UTF_8))

        outSignalSeq.set(0L)
        lastInSignalSeq.set(0L)
        sendSignalingKey = keys.sendKey
        recvSignalingKey = keys.recvKey

        synchronized(signalWriteLock) {
            signalWriter = writer
            if (pendingOutgoingSignals.isNotEmpty()) {
                pendingOutgoingSignals.forEach { msg ->
                    val encLine = CryptoManager.encryptSignalingLine(
                        keys.sendKey,
                        outSignalSeq.incrementAndGet(),
                        msg
                    )
                    writer.write(encLine)
                    writer.newLine()
                }
                writer.flush()
                pendingOutgoingSignals.clear()
            }
        }

        // Start WebRTC engine (DTLS-SRTP media); Group Owner sends the initial SDP offer
        webRtcManager?.initialize(isOfferer = isGroupOwnerRole)
        startSignalingReader(reader)
    }

    private fun startSignalingReader(reader: BufferedReader) {
        readJob = scope.launch {
            try {
                while (isActive && !terminating.get()) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    handleSignalingMessage(line)
                }
                if (!terminating.get()) {
                    Log.d(TAG, "Peer closed WebRTC signaling socket")
                    endCallInternal(notifyBus = true, sendBye = false, reason = "Call ended")
                }
            } catch (e: Exception) {
                if (scope.isActive && !terminating.get()) {
                    Log.w(TAG, "WebRTC signaling reader ended: ${e.message}")
                    endCallInternal(notifyBus = true, sendBye = false, reason = "Call ended")
                }
            }
        }
    }

    private fun handleSignalingMessage(rawLine: String) {
        try {
            val key = recvSignalingKey ?: return
            val (seq, rawJson) = CryptoManager.decryptSignalingLine(key, rawLine) ?: run {
                Log.w(TAG, "Dropped unencrypted or tampered signaling payload")
                return
            }
            if (seq <= lastInSignalSeq.get()) {
                Log.w(TAG, "Dropped out-of-order/replayed signaling seq=$seq")
                return
            }
            lastInSignalSeq.set(seq)

            val json = JSONObject(rawJson)
            when (json.optString("type")) {
                "offer" -> {
                    val sdp = json.getString("sdp")
                    Log.d(TAG, "Received E2EE WebRTC SDP offer")
                    webRtcManager?.onRemoteOfferReceived(sdp)
                }
                "answer" -> {
                    val sdp = json.getString("sdp")
                    Log.d(TAG, "Received E2EE WebRTC SDP answer")
                    webRtcManager?.onRemoteAnswerReceived(sdp)
                }
                "ice" -> {
                    val sdpMid = json.optString("sdpMid")
                    val mLineIndex = json.optInt("sdpMLineIndex", 0)
                    val candidate = json.getString("candidate")
                    webRtcManager?.onRemoteIceCandidateReceived(sdpMid, mLineIndex, candidate)
                }
                "bye" -> {
                    Log.d(TAG, "Peer sent E2EE WebRTC bye")
                    endCallInternal(notifyBus = true, sendBye = false, reason = "Call ended")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring malformed signaling payload: ${e.message}")
        }
    }

    private fun sendSignalingJson(json: JSONObject) {
        val serialized = json.toString()
        scope.launch {
            if (terminating.get()) return@launch
            try {
                synchronized(signalWriteLock) {
                    val writer = signalWriter
                    val key = sendSignalingKey
                    if (writer == null || key == null) {
                        pendingOutgoingSignals.add(serialized)
                    } else {
                        val encLine = CryptoManager.encryptSignalingLine(
                            key,
                            outSignalSeq.incrementAndGet(),
                            serialized
                        )
                        writer.write(encLine)
                        writer.newLine()
                        writer.flush()
                    }
                }
            } catch (e: Exception) {
                if (!terminating.get()) {
                    Log.w(TAG, "Failed to write signaling message: ${e.message}")
                }
            }
        }
    }

    // ======================== WebRtcAudioCallManager.Listener ========================

    override fun onLocalOffer(sdp: SessionDescription) {
        sendSignalingJson(JSONObject().apply {
            put("type", "offer")
            put("sdp", sdp.description)
        })
    }

    override fun onLocalAnswer(sdp: SessionDescription) {
        sendSignalingJson(JSONObject().apply {
            put("type", "answer")
            put("sdp", sdp.description)
        })
    }

    override fun onLocalIceCandidate(candidate: IceCandidate) {
        sendSignalingJson(JSONObject().apply {
            put("type", "ice")
            put("sdpMid", candidate.sdpMid ?: "")
            put("sdpMLineIndex", candidate.sdpMLineIndex)
            put("candidate", candidate.sdp)
        })
    }

    override fun onConnected() {
        isWebRtcConnected = true
        isReconnecting = false
        if (connectedSinceMs == 0L) {
            connectedSinceMs = System.currentTimeMillis()
        }
        refreshNotification()
        if (notifyCallBus && !terminating.get()) {
            CallSessionBus.notifyConnected()
        }
    }

    override fun onReconnecting() {
        isReconnecting = true
        refreshNotification()
        if (notifyCallBus && !terminating.get()) {
            CallSessionBus.notifyReconnecting()
        }
    }

    override fun onDisconnected(reason: String) {
        endCallInternal(notifyBus = true, sendBye = false, reason = reason)
    }

    override fun onError(message: String) {
        Log.e(TAG, "WebRTC error: $message")
        endCallInternal(notifyBus = true, sendBye = true, reason = message)
    }

    // ======================== Mute & Cleanup ========================

    private fun onMuteUpdated(muted: Boolean) {
        webRtcManager?.setMuted(muted)
        refreshNotification()
    }

    private fun closeSignalingSockets() {
        synchronized(signalWriteLock) {
            pendingOutgoingSignals.clear()
            try { signalWriter?.close() } catch (_: Exception) {}
            signalWriter = null
        }
        try { signalingSocket?.close() } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
        signalingSocket = null
        serverSocket = null
    }

    private fun endCallInternal(notifyBus: Boolean, sendBye: Boolean, reason: String) {
        if (!terminating.compareAndSet(false, true)) return
        if (notifyBus && notifyCallBus) {
            CallSessionBus.notifyEnded(reason)
        }
        connectJob?.cancel()
        readJob?.cancel()
        webRtcManager?.dispose()
        webRtcManager = null

        val writerSnapshot = synchronized(signalWriteLock) {
            val w = signalWriter
            signalWriter = null
            pendingOutgoingSignals.clear()
            w
        }
        val keySnapshot = sendSignalingKey
        sendSignalingKey = null
        recvSignalingKey = null
        val sockSnapshot = signalingSocket
        val srvSnapshot = serverSocket
        signalingSocket = null
        serverSocket = null

        Thread({
            if (sendBye && writerSnapshot != null && keySnapshot != null) {
                try {
                    val byeEnc = CryptoManager.encryptSignalingLine(
                        keySnapshot,
                        outSignalSeq.incrementAndGet(),
                        JSONObject().put("type", "bye").toString()
                    )
                    writerSnapshot.write(byeEnc)
                    writerSnapshot.newLine()
                    writerSnapshot.flush()
                } catch (_: Exception) {}
            }
            try { writerSnapshot?.close() } catch (_: Exception) {}
            try { sockSnapshot?.close() } catch (_: Exception) {}
            try { srvSnapshot?.close() } catch (_: Exception) {}
        }, "LanvoxCallBye").start()

        releaseBackgroundLocks()
        stopSelf()
    }

    // ======================== Wake & Wi-Fi Locks ========================

    @Suppress("DEPRECATION")
    private fun acquireBackgroundLocks() {
        try {
            val pm = getSystemService(POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lanvox:webrtc_audio_wake")?.apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire CPU wake lock: ${e.message}")
        }

        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "lanvox:webrtc_wifi_lock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire Wi-Fi lock: ${e.message}")
        }
    }

    private fun releaseBackgroundLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null

        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
        wifiLock = null
    }

    // ======================== Ongoing Foreground Notification ========================

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.call_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.call_notif_channel_desc)
                setSound(null, null)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun refreshNotification() {
        if (!isRunning || terminating.get()) return
        val statusText = when {
            isReconnecting -> getString(R.string.call_notif_reconnecting, peerName)
            isMuted && isWebRtcConnected -> getString(R.string.call_notif_muted, peerName)
            isWebRtcConnected -> getString(R.string.call_notif_active, peerName)
            else -> getString(R.string.call_notif_connecting)
        }
        getSystemService(NotificationManager::class.java)
            ?.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun buildNotification(statusText: String): Notification {
        val targetClass = if (useWebRtcVideo || !notifyCallBus) {
            VideoCallActivity::class.java
        } else {
            AudioCallActivity::class.java
        }
        val openCallIntent = Intent(this, targetClass).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AudioCallActivity.EXTRA_PEER_ID, peerId)
            putExtra(AudioCallActivity.EXTRA_PEER_NAME, peerName)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            100,
            openCallIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteIntent = PendingIntent.getService(
            this,
            101,
            Intent(this, AudioCallService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val endIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, AudioCallService::class.java).setAction(ACTION_END_CALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteLabel = if (isMuted) getString(R.string.unmute) else getString(R.string.mute)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPendingIntent)
            .addAction(
                if (isMuted) R.drawable.ic_mic else R.drawable.ic_mic_off,
                muteLabel,
                muteIntent
            )
            .addAction(R.drawable.ic_phone_off, getString(R.string.end_call), endIntent)
            .apply {
                if (isWebRtcConnected && connectedSinceMs > 0L) {
                    setUsesChronometer(true)
                    setWhen(connectedSinceMs)
                }
            }
            .build()
    }
}
