package com.example.wifip2pchat

import android.content.Context
import android.util.Log
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.AudioDeviceModule
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Encapsulates the WebRTC audio + optional H.264/VP8 video stack for peer-to-peer Wi-Fi Direct calls:
 *  - Shared root [EglBase] & hardware-backed [DefaultVideoEncoderFactory]/[DefaultVideoDecoderFactory]
 *  - [JavaAudioDeviceModule] (hardware AEC, NS, AGC + error telemetry)
 *  - Opus SDP voice optimization (`maxaveragebitrate=28000;useinbandfec=1;usedtx=1;stereo=0;ptime=20`)
 *    applied before both `setLocalDescription` and `setRemoteDescription` on offers & answers
 *  - Optional [CameraVideoCapturer] video track (480p @ 24 fps, adaptive bitrate/resolution/fps)
 *  - Periodic `PeerConnection.getStats` telemetry & [AdaptiveCallQualityController] closed-loop tuning
 */
class WebRtcAudioCallManager(
    context: Context,
    private val listener: Listener,
    private val enableVideo: Boolean = false
) {

    interface Listener {
        fun onLocalOffer(sdp: SessionDescription)
        fun onLocalAnswer(sdp: SessionDescription)
        fun onLocalIceCandidate(candidate: IceCandidate)
        fun onConnected()
        fun onReconnecting()
        fun onDisconnected(reason: String)
        fun onError(message: String)
        fun onQualityStatsUpdated(
            audioKbps: Int,
            videoBytesPerSec: Long,
            rttMs: Int,
            lossFraction: Float,
            qualityLabel: String
        ) {}
    }

    companion object {
        private const val TAG = "WebRtcAudioCallManager"
        private const val STATS_TAG = "LanVoxMediaStats"
        private const val AUDIO_TRACK_ID = "LANVOX_AUDIO_TRACK"
        private const val VIDEO_TRACK_ID = "LANVOX_VIDEO_TRACK"
        private const val STREAM_ID = "LANVOX_AV_STREAM"
        private val webrtcInitialized = AtomicBoolean(false)
        private val eglLock = Any()

        @Volatile
        private var sharedEglBase: EglBase? = null

        fun getSharedEglBaseContext(): EglBase.Context {
            sharedEglBase?.let { return it.eglBaseContext }
            synchronized(eglLock) {
                val created = sharedEglBase ?: EglBase.create().also { sharedEglBase = it }
                return created.eglBaseContext
            }
        }

        private fun ensureWebRtcInitialized(appContext: Context) {
            if (webrtcInitialized.compareAndSet(false, true)) {
                val options = PeerConnectionFactory.InitializationOptions.builder(appContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
                PeerConnectionFactory.initialize(options)
                Log.d(TAG, "WebRTC native PeerConnectionFactory initialized")
            }
        }
    }

    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LanvoxWebRtc").apply { priority = Thread.NORM_PRIORITY + 1 }
    }
    private val statsExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "LanvoxRtcStats").apply { isDaemon = true }
    }
    private val disposed = AtomicBoolean(false)

    private var audioDeviceModule: AudioDeviceModule? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var audioSender: RtpSender? = null

    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var remoteVideoTrack: VideoTrack? = null
    private var videoSender: RtpSender? = null

    @Volatile private var localSink: VideoSink? = null
    @Volatile private var remoteSink: VideoSink? = null

    private var peerConnection: PeerConnection? = null
    private val qualityController = AdaptiveCallQualityController(
        initialQuality = MediaQualityPrefs.getQuality(appContext)
    )

    @Volatile private var remoteDescriptionSet = false
    private val pendingRemoteIceCandidates = mutableListOf<IceCandidate>()
    @Volatile private var isMuted = false
    @Volatile private var statsStarted = false

    // Previous stats snapshot for per-interval rate computation
    private var prevAudioBytesSent = -1L
    private var prevAudioTsMs = 0.0
    private var prevVideoBytesSent = -1L
    private var prevVideoTsMs = 0.0
    private var prevPacketsLost = -1L
    private var prevPacketsTotal = -1L

    fun initialize(isOfferer: Boolean) {
        if (disposed.get()) return
        executor.execute {
            if (disposed.get()) return@execute
            try {
                ensureWebRtcInitialized(appContext)

                val adm = buildAudioDeviceModule()
                audioDeviceModule = adm

                val factoryBuilder = PeerConnectionFactory.builder()
                    .setAudioDeviceModule(adm)
                if (enableVideo) {
                    val eglCtx = getSharedEglBaseContext()
                    factoryBuilder
                        .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglCtx, true, true))
                        .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglCtx))
                }
                val factory = factoryBuilder.createPeerConnectionFactory()
                peerConnectionFactory = factory

                val audioConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googTypingNoiseDetection", "true"))
                }

                val source = factory.createAudioSource(audioConstraints)
                audioSource = source

                val track = factory.createAudioTrack(AUDIO_TRACK_ID, source).apply {
                    setEnabled(!isMuted)
                }
                localAudioTrack = track

                val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
                    sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                    iceTransportsType = PeerConnection.IceTransportsType.ALL
                    tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
                    bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                    rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                    continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
                }

                val pc = factory.createPeerConnection(rtcConfig, peerConnectionObserver)
                if (pc == null) {
                    listener.onError("Failed to create WebRTC PeerConnection")
                    return@execute
                }
                peerConnection = pc
                audioSender = pc.addTrack(track, listOf(STREAM_ID))
                applyAudioBitrateCap(qualityController.currentAudioTier.maxBitrateBps)

                if (enableVideo) {
                    setupLocalVideoTrack(factory, pc)
                }

                Log.d(TAG, "WebRTC stack ready (isOfferer=$isOfferer, enableVideo=$enableVideo)")
                if (isOfferer) {
                    createAndSendOffer(pc)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "WebRTC initialization failed: ${t.message}", t)
                listener.onError("WebRTC init failed: ${t.message ?: "unknown error"}")
            }
        }
    }

    fun attachVideoSinks(local: VideoSink?, remote: VideoSink?) {
        executor.execute {
            if (disposed.get()) return@execute
            val prevLocal = localSink
            if (prevLocal != null && prevLocal !== local) {
                runCatching { localVideoTrack?.removeSink(prevLocal) }
            }
            localSink = local
            if (local != null) {
                runCatching { localVideoTrack?.addSink(local) }
            }

            val prevRemote = remoteSink
            if (prevRemote != null && prevRemote !== remote) {
                runCatching { remoteVideoTrack?.removeSink(prevRemote) }
            }
            remoteSink = remote
            if (remote != null) {
                runCatching { remoteVideoTrack?.addSink(remote) }
            }
        }
    }

    fun switchCamera() {
        if (!enableVideo || disposed.get()) return
        executor.execute {
            runCatching {
                videoCapturer?.switchCamera(null)
            }.onFailure {
                Log.w(TAG, "Camera switch failed: ${it.message}")
            }
        }
    }

    fun setMuted(muted: Boolean) {
        isMuted = muted
        if (disposed.get()) return
        executor.execute {
            if (disposed.get()) return@execute
            try {
                localAudioTrack?.setEnabled(!muted)
                audioDeviceModule?.setMicrophoneMute(muted)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to update WebRTC mute state: ${e.message}")
            }
        }
    }

    fun onRemoteOfferReceived(sdpDescription: String) {
        if (disposed.get()) return
        executor.execute {
            val pc = peerConnection ?: return@execute
            val tunedSdp = SdpMediaOptimizer.tuneOpusSdp(
                sdpDescription = sdpDescription,
                maxAverageBitrateBps = qualityController.currentAudioTier.maxBitrateBps
            )
            val offer = SessionDescription(SessionDescription.Type.OFFER, tunedSdp)
            pc.setRemoteDescription(object : SimpleSdpObserver("setRemoteOffer") {
                override fun onSetSuccess() {
                    remoteDescriptionSet = true
                    flushPendingIceCandidates(pc)
                    createAndSendAnswer(pc)
                }

                override fun onSetFailure(error: String?) {
                    listener.onError("Remote offer rejected: $error")
                }
            }, offer)
        }
    }

    fun onRemoteAnswerReceived(sdpDescription: String) {
        if (disposed.get()) return
        executor.execute {
            val pc = peerConnection ?: return@execute
            val tunedSdp = SdpMediaOptimizer.tuneOpusSdp(
                sdpDescription = sdpDescription,
                maxAverageBitrateBps = qualityController.currentAudioTier.maxBitrateBps
            )
            val answer = SessionDescription(SessionDescription.Type.ANSWER, tunedSdp)
            pc.setRemoteDescription(object : SimpleSdpObserver("setRemoteAnswer") {
                override fun onSetSuccess() {
                    remoteDescriptionSet = true
                    flushPendingIceCandidates(pc)
                }

                override fun onSetFailure(error: String?) {
                    listener.onError("Remote answer rejected: $error")
                }
            }, answer)
        }
    }

    fun onRemoteIceCandidateReceived(sdpMid: String, sdpMLineIndex: Int, sdpCandidate: String) {
        if (disposed.get()) return
        val candidate = IceCandidate(sdpMid, sdpMLineIndex, sdpCandidate)
        executor.execute {
            if (disposed.get()) return@execute
            val pc = peerConnection
            if (pc == null || !remoteDescriptionSet) {
                pendingRemoteIceCandidates.add(candidate)
            } else {
                pc.addIceCandidate(candidate)
            }
        }
    }

    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        statsExecutor.shutdownNow()
        executor.execute {
            try {
                pendingRemoteIceCandidates.clear()
                localAudioTrack?.setEnabled(false)
                localVideoTrack?.setEnabled(false)

                localSink?.let { sink -> runCatching { localVideoTrack?.removeSink(sink) } }
                remoteSink?.let { sink -> runCatching { remoteVideoTrack?.removeSink(sink) } }
                localSink = null
                remoteSink = null

                videoCapturer?.let { cap ->
                    runCatching { cap.stopCapture() }
                    runCatching { cap.dispose() }
                }
                videoCapturer = null

                try { peerConnection?.close() } catch (_: Exception) {}
                try { peerConnection?.dispose() } catch (_: Exception) {}
                peerConnection = null
                audioSender = null
                videoSender = null

                try { localVideoTrack?.dispose() } catch (_: Exception) {}
                localVideoTrack = null
                remoteVideoTrack = null

                try { videoSource?.dispose() } catch (_: Exception) {}
                videoSource = null

                try { surfaceTextureHelper?.dispose() } catch (_: Exception) {}
                surfaceTextureHelper = null

                try { localAudioTrack?.dispose() } catch (_: Exception) {}
                localAudioTrack = null

                try { audioSource?.dispose() } catch (_: Exception) {}
                audioSource = null

                try { audioDeviceModule?.release() } catch (_: Exception) {}
                audioDeviceModule = null

                try { peerConnectionFactory?.dispose() } catch (_: Exception) {}
                peerConnectionFactory = null

                Log.d(TAG, "WebRTC resources disposed cleanly")
            } catch (e: Exception) {
                Log.w(TAG, "Error disposing WebRTC stack: ${e.message}")
            } finally {
                executor.shutdown()
            }
        }
    }

    // ======================== Internal WebRTC helpers ========================

    private fun setupLocalVideoTrack(factory: PeerConnectionFactory, pc: PeerConnection) {
        val enumerator = Camera2Enumerator(appContext)
        val deviceNames = enumerator.deviceNames
        val chosen = deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
            ?: deviceNames.firstOrNull()
        if (chosen == null) {
            Log.w(TAG, "No Camera2 devices available for WebRTC video")
            return
        }

        val capturer = enumerator.createCapturer(chosen, null)
        if (capturer == null) {
            Log.w(TAG, "Could not create Camera2 VideoCapturer for $chosen")
            return
        }
        videoCapturer = capturer

        val texHelper = SurfaceTextureHelper.create("LanvoxCaptureThread", getSharedEglBaseContext())
        surfaceTextureHelper = texHelper

        val vSource = factory.createVideoSource(capturer.isScreencast)
        videoSource = vSource
        capturer.initialize(texHelper, appContext, vSource.capturerObserver)

        val initialTier = qualityController.currentVideoTier
        runCatching {
            capturer.startCapture(initialTier.captureWidth, initialTier.captureHeight, initialTier.maxFramerate)
        }.onFailure { err ->
            Log.w(TAG, "Camera startCapture fallback to 640x480@15: ${err.message}")
            runCatching { capturer.startCapture(640, 480, 15) }
        }

        val vTrack = factory.createVideoTrack(VIDEO_TRACK_ID, vSource).apply {
            setEnabled(true)
        }
        localVideoTrack = vTrack
        localSink?.let { sink -> runCatching { vTrack.addSink(sink) } }

        videoSender = pc.addTrack(vTrack, listOf(STREAM_ID))
        applyVideoTierParameters(initialTier)
    }

    private fun applyAudioBitrateCap(bitrateBps: Int) {
        val sender = audioSender ?: return
        runCatching {
            val params = sender.parameters
            var changed = false
            for (enc in params.encodings) {
                if (enc.maxBitrateBps != bitrateBps) {
                    enc.maxBitrateBps = bitrateBps
                    changed = true
                }
            }
            if (changed) {
                sender.parameters = params
            }
        }.onFailure {
            Log.w(TAG, "Unable to set audio maxBitrateBps=$bitrateBps: ${it.message}")
        }
    }

    private fun applyVideoTierParameters(tier: AdaptiveCallQualityController.VideoTier) {
        val sender = videoSender ?: return
        runCatching {
            val params = sender.parameters
            for (enc in params.encodings) {
                enc.maxBitrateBps = tier.maxBitrateBps
                enc.minBitrateBps = tier.minBitrateBps
                enc.maxFramerate = tier.maxFramerate
                enc.scaleResolutionDownBy = tier.scaleResolutionDownBy
            }
            sender.parameters = params
        }.onFailure {
            Log.w(TAG, "Unable to set video RTP parameters (${tier.label}): ${it.message}")
        }
        runCatching {
            videoCapturer?.changeCaptureFormat(tier.captureWidth, tier.captureHeight, tier.maxFramerate)
        }
    }

    private fun startStatsPollingIfNeeded() {
        if (statsStarted || disposed.get()) return
        statsStarted = true
        statsExecutor.scheduleAtFixedRate({
            if (disposed.get()) return@scheduleAtFixedRate
            executor.execute {
                val pc = peerConnection ?: return@execute
                if (disposed.get()) return@execute
                pc.getStats { report ->
                    processStatsReport(report)
                }
            }
        }, 2L, 2L, TimeUnit.SECONDS)
    }

    private fun processStatsReport(report: org.webrtc.RTCStatsReport) {
        var audioBytes = 0L
        var audioTsMs = 0.0
        var videoBytes = 0L
        var videoTsMs = 0.0
        var rttMs = 0
        var packetsLostAccum = 0L
        var packetsTotalAccum = 0L
        var foundLossStats = false

        for (stat in report.statsMap.values) {
            val members = stat.members
            when (stat.type) {
                "outbound-rtp" -> {
                    val kind = (members["kind"] ?: members["mediaType"])?.toString()
                    val bytes = (members["bytesSent"] as? Number)?.toLong() ?: 0L
                    if (kind == "audio") {
                        audioBytes += bytes
                        audioTsMs = stat.timestampUs / 1000.0
                    } else if (kind == "video") {
                        videoBytes += bytes
                        videoTsMs = stat.timestampUs / 1000.0
                    }
                }
                "remote-inbound-rtp", "inbound-rtp" -> {
                    val lost = (members["packetsLost"] as? Number)?.toLong() ?: 0L
                    val recv = (members["packetsReceived"] as? Number)?.toLong() ?: 0L
                    val sent = (members["packetsSent"] as? Number)?.toLong() ?: 0L
                    if (lost >= 0) {
                        packetsLostAccum += lost
                        packetsTotalAccum += (recv + sent + lost)
                        foundLossStats = true
                    }
                    val rttSec = (members["roundTripTime"] as? Number)?.toDouble()
                    if (rttSec != null && rttSec > 0.0) {
                        rttMs = maxOf(rttMs, (rttSec * 1000.0).toInt())
                    }
                }
                "candidate-pair" -> {
                    val state = members["state"]?.toString()
                    val nominated = members["nominated"] as? Boolean ?: false
                    if (state == "succeeded" || nominated) {
                        val rttSec = (members["currentRoundTripTime"] as? Number)?.toDouble()
                        if (rttSec != null && rttSec > 0.0) {
                            rttMs = maxOf(rttMs, (rttSec * 1000.0).toInt())
                        }
                    }
                }
            }
        }

        val audioKbps = if (prevAudioBytesSent >= 0L && audioTsMs > prevAudioTsMs) {
            val dtSec = (audioTsMs - prevAudioTsMs) / 1000.0
            val deltaBits = (audioBytes - prevAudioBytesSent).coerceAtLeast(0L) * 8.0
            ((deltaBits / dtSec) / 1000.0).toInt()
        } else {
            0
        }
        if (audioTsMs > 0.0) {
            prevAudioBytesSent = audioBytes
            prevAudioTsMs = audioTsMs
        }

        val videoBytesPerSec = if (prevVideoBytesSent >= 0L && videoTsMs > prevVideoTsMs) {
            val dtSec = (videoTsMs - prevVideoTsMs) / 1000.0
            ((videoBytes - prevVideoBytesSent).coerceAtLeast(0L) / dtSec).toLong()
        } else {
            0L
        }
        if (videoTsMs > 0.0) {
            prevVideoBytesSent = videoBytes
            prevVideoTsMs = videoTsMs
        }

        val lossFraction = if (foundLossStats && prevPacketsTotal >= 0L && packetsTotalAccum > prevPacketsTotal) {
            val dLost = (packetsLostAccum - prevPacketsLost).coerceAtLeast(0L).toFloat()
            val dTotal = (packetsTotalAccum - prevPacketsTotal).coerceAtLeast(1L).toFloat()
            (dLost / dTotal).coerceIn(0f, 1f)
        } else {
            0f
        }
        if (foundLossStats) {
            prevPacketsLost = packetsLostAccum
            prevPacketsTotal = packetsTotalAccum
        }

        val updated = qualityController.evaluate(
            packetLossFraction = lossFraction.toDouble(),
            rttMs = rttMs.toDouble()
        )

        if (updated.audioChanged) {
            Log.i(STATS_TAG, "Adaptive audio tier -> ${updated.audioTier.label} (rtt=${rttMs}ms, loss=${String.format(Locale.US, "%.1f%%", lossFraction * 100f)})")
            applyAudioBitrateCap(updated.audioTier.maxBitrateBps)
        }
        if (enableVideo && updated.videoChanged) {
            Log.i(STATS_TAG, "Adaptive video tier -> ${updated.videoTier.label} (rtt=${rttMs}ms, loss=${String.format(Locale.US, "%.1f%%", lossFraction * 100f)})")
            applyVideoTierParameters(updated.videoTier)
        }

        val label = if (enableVideo) updated.videoTier.label else updated.audioTier.label
        Log.i(
            STATS_TAG,
            "stats: audio=${audioKbps}kbps, video=${videoBytesPerSec}B/s, rtt=${rttMs}ms, loss=${String.format(Locale.US, "%.1f%%", lossFraction * 100f)}, tier=$label"
        )
        listener.onQualityStatsUpdated(audioKbps, videoBytesPerSec, rttMs, lossFraction, label)
    }

    private fun buildAudioDeviceModule(): JavaAudioDeviceModule {
        val useHwAec = JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()
        val useHwNs = JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()
        Log.d(TAG, "JavaAudioDeviceModule hardware AEC=$useHwAec, hardware NS=$useHwNs")

        return JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(useHwAec)
            .setUseHardwareNoiseSuppressor(useHwNs)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(errorMessage: String?) {
                    Log.e(TAG, "WebRTC AudioRecord init error: $errorMessage")
                    listener.onError("Microphone init failed")
                }

                override fun onWebRtcAudioRecordStartError(
                    errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
                    errorMessage: String?
                ) {
                    Log.e(TAG, "WebRTC AudioRecord start error ($errorCode): $errorMessage")
                    listener.onError("Microphone capture error")
                }

                override fun onWebRtcAudioRecordError(errorMessage: String?) {
                    Log.e(TAG, "WebRTC AudioRecord runtime error: $errorMessage")
                }
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(errorMessage: String?) {
                    Log.e(TAG, "WebRTC AudioTrack init error: $errorMessage")
                }

                override fun onWebRtcAudioTrackStartError(
                    errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode?,
                    errorMessage: String?
                ) {
                    Log.e(TAG, "WebRTC AudioTrack start error ($errorCode): $errorMessage")
                }

                override fun onWebRtcAudioTrackError(errorMessage: String?) {
                    Log.e(TAG, "WebRTC AudioTrack runtime error: $errorMessage")
                }
            })
            .createAudioDeviceModule()
    }

    private fun createAndSendOffer(pc: PeerConnection) {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (enableVideo) "true" else "false"))
        }
        pc.createOffer(object : SimpleSdpObserver("createOffer") {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null || disposed.get()) return
                val tuned = SessionDescription(
                    sdp.type,
                    SdpMediaOptimizer.tuneOpusSdp(
                        sdpDescription = sdp.description,
                        maxAverageBitrateBps = qualityController.currentAudioTier.maxBitrateBps
                    )
                )
                pc.setLocalDescription(object : SimpleSdpObserver("setLocalOffer") {
                    override fun onSetSuccess() {
                        listener.onLocalOffer(tuned)
                    }

                    override fun onSetFailure(error: String?) {
                        listener.onError("Failed to set local offer: $error")
                    }
                }, tuned)
            }

            override fun onCreateFailure(error: String?) {
                listener.onError("Failed to create offer: $error")
            }
        }, constraints)
    }

    private fun createAndSendAnswer(pc: PeerConnection) {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (enableVideo) "true" else "false"))
        }
        pc.createAnswer(object : SimpleSdpObserver("createAnswer") {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null || disposed.get()) return
                val tuned = SessionDescription(
                    sdp.type,
                    SdpMediaOptimizer.tuneOpusSdp(
                        sdpDescription = sdp.description,
                        maxAverageBitrateBps = qualityController.currentAudioTier.maxBitrateBps
                    )
                )
                pc.setLocalDescription(object : SimpleSdpObserver("setLocalAnswer") {
                    override fun onSetSuccess() {
                        listener.onLocalAnswer(tuned)
                    }

                    override fun onSetFailure(error: String?) {
                        listener.onError("Failed to set local answer: $error")
                    }
                }, tuned)
            }

            override fun onCreateFailure(error: String?) {
                listener.onError("Failed to create answer: $error")
            }
        }, constraints)
    }

    private fun flushPendingIceCandidates(pc: PeerConnection) {
        if (pendingRemoteIceCandidates.isEmpty()) return
        Log.d(TAG, "Flushing ${pendingRemoteIceCandidates.size} buffered ICE candidates")
        pendingRemoteIceCandidates.forEach { pc.addIceCandidate(it) }
        pendingRemoteIceCandidates.clear()
    }

    private val peerConnectionObserver = object : PeerConnection.Observer {
        override fun onSignalingChange(newState: PeerConnection.SignalingState?) {
            Log.d(TAG, "Signaling state -> $newState")
        }

        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
            Log.d(TAG, "ICE connection state -> $newState")
            if (disposed.get()) return
            when (newState) {
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.COMPLETED -> {
                    startStatsPollingIfNeeded()
                    listener.onConnected()
                }
                PeerConnection.IceConnectionState.DISCONNECTED -> listener.onReconnecting()
                PeerConnection.IceConnectionState.FAILED ->
                    listener.onDisconnected("WebRTC ICE connection failed")
                PeerConnection.IceConnectionState.CLOSED ->
                    listener.onDisconnected("Call ended")
                else -> Unit
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) {
            Log.d(TAG, "ICE receiving media -> $receiving")
        }

        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {
            Log.d(TAG, "ICE gathering state -> $newState")
        }

        override fun onIceCandidate(candidate: IceCandidate?) {
            if (candidate != null && !disposed.get()) {
                listener.onLocalIceCandidate(candidate)
            }
        }

        override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>?) = Unit

        override fun onAddStream(stream: MediaStream?) {
            val remoteVideo = stream?.videoTracks?.firstOrNull()
            if (remoteVideo != null) {
                executor.execute {
                    remoteVideoTrack = remoteVideo
                    remoteSink?.let { sink -> runCatching { remoteVideo.addSink(sink) } }
                }
            }
            Log.d(TAG, "Remote WebRTC stream attached (audio=${stream?.audioTracks?.size ?: 0}, video=${stream?.videoTracks?.size ?: 0})")
        }

        override fun onRemoveStream(stream: MediaStream?) = Unit

        override fun onDataChannel(dataChannel: DataChannel?) = Unit

        override fun onRenegotiationNeeded() = Unit

        override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
            val track = receiver?.track()
            if (track is VideoTrack) {
                executor.execute {
                    remoteVideoTrack = track
                    remoteSink?.let { sink -> runCatching { track.addSink(sink) } }
                }
            }
            Log.d(TAG, "Remote WebRTC RTP track ready: ${track?.kind()}")
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            val track = transceiver?.receiver?.track()
            if (track is VideoTrack) {
                executor.execute {
                    remoteVideoTrack = track
                    remoteSink?.let { sink -> runCatching { track.addSink(sink) } }
                }
            }
        }
    }

    private open class SimpleSdpObserver(private val label: String) : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) {
            Log.e(TAG, "$label createFailure: $error")
        }

        override fun onSetFailure(error: String?) {
            Log.e(TAG, "$label setFailure: $error")
        }
    }
}
