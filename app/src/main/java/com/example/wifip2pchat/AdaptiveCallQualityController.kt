package com.example.wifip2pchat

/**
 * Hysteresis-guarded adaptive quality state machine for WebRTC audio and video calls.
 *
 * Polls packet loss & RTT telemetry (collected from `PeerConnection.getStats`):
 *  - Downgrades bitrate / resolution / fps only after sustained poor link samples
 *  - Upgrades smoothly after sustained healthy link samples so transient Wi-Fi Direct
 *    spikes never cause oscillatory codec reconfiguration.
 */
class AdaptiveCallQualityController(
    private val degradeSampleThreshold: Int = 2,
    private val recoverSampleThreshold: Int = 4,
    private val badLossFraction: Double = 0.04,
    private val badRttMs: Double = 180.0,
    private val goodLossFraction: Double = 0.015,
    private val goodRttMs: Double = 95.0,
    initialQuality: MediaQuality = MediaQuality.BALANCED
) {

    enum class AudioTier(val maxBitrateBps: Int, val label: String) {
        LOW(14_000, "14 kbps"),
        BALANCED(24_000, "24 kbps"),
        HIGH(32_000, "32 kbps")
    }

    enum class VideoTier(
        val maxBitrateBps: Int,
        val minBitrateBps: Int,
        val maxFramerate: Int,
        val scaleResolutionDownBy: Double,
        val captureWidth: Int,
        val captureHeight: Int,
        val label: String
    ) {
        LOW(180_000, 80_000, 12, 2.0, 320, 240, "240p·12fps"),
        REDUCED(350_000, 120_000, 15, 1.33, 480, 360, "360p·15fps"),
        STANDARD(550_000, 180_000, 20, 1.0, 640, 480, "480p·20fps"),
        OPTIMAL(1_200_000, 250_000, 24, 1.0, 640, 480, "480p·24fps")
    }

    data class QualityUpdate(
        val audioTier: AudioTier,
        val audioChanged: Boolean,
        val videoTier: VideoTier,
        val videoChanged: Boolean
    )

    var currentAudioTier: AudioTier = when (initialQuality) {
        MediaQuality.DATA_SAVER -> AudioTier.LOW
        MediaQuality.BALANCED -> AudioTier.BALANCED
        MediaQuality.ORIGINAL -> AudioTier.HIGH
    }
        private set

    var currentVideoTier: VideoTier = when (initialQuality) {
        MediaQuality.DATA_SAVER -> VideoTier.REDUCED
        MediaQuality.BALANCED -> VideoTier.STANDARD
        MediaQuality.ORIGINAL -> VideoTier.OPTIMAL
    }
        private set

    private var consecutiveBad = 0
    private var consecutiveGood = 0

    fun evaluate(packetLossFraction: Double, rttMs: Double): QualityUpdate {
        val safeLoss = packetLossFraction.coerceIn(0.0, 1.0)
        val safeRtt = rttMs.coerceAtLeast(0.0)
        val isBad = safeLoss >= badLossFraction || safeRtt >= badRttMs
        val isGood = safeLoss <= goodLossFraction && (safeRtt <= 0.0 || safeRtt <= goodRttMs)

        var audioChanged = false
        var videoChanged = false

        when {
            isBad -> {
                consecutiveBad++
                consecutiveGood = 0
                if (consecutiveBad >= degradeSampleThreshold) {
                    consecutiveBad = 0
                    val nextAudio = stepDownAudio(currentAudioTier)
                    if (nextAudio != currentAudioTier) {
                        currentAudioTier = nextAudio
                        audioChanged = true
                    }
                    val nextVideo = stepDownVideo(currentVideoTier)
                    if (nextVideo != currentVideoTier) {
                        currentVideoTier = nextVideo
                        videoChanged = true
                    }
                }
            }
            isGood -> {
                consecutiveGood++
                consecutiveBad = 0
                if (consecutiveGood >= recoverSampleThreshold) {
                    consecutiveGood = 0
                    val nextAudio = stepUpAudio(currentAudioTier)
                    if (nextAudio != currentAudioTier) {
                        currentAudioTier = nextAudio
                        audioChanged = true
                    }
                    val nextVideo = stepUpVideo(currentVideoTier)
                    if (nextVideo != currentVideoTier) {
                        currentVideoTier = nextVideo
                        videoChanged = true
                    }
                }
            }
            else -> {
                consecutiveBad = 0
                consecutiveGood = 0
            }
        }

        return QualityUpdate(
            audioTier = currentAudioTier,
            audioChanged = audioChanged,
            videoTier = currentVideoTier,
            videoChanged = videoChanged
        )
    }

    private fun stepDownAudio(tier: AudioTier): AudioTier = when (tier) {
        AudioTier.HIGH -> AudioTier.BALANCED
        AudioTier.BALANCED -> AudioTier.LOW
        AudioTier.LOW -> AudioTier.LOW
    }

    private fun stepUpAudio(tier: AudioTier): AudioTier = when (tier) {
        AudioTier.LOW -> AudioTier.BALANCED
        AudioTier.BALANCED -> AudioTier.HIGH
        AudioTier.HIGH -> AudioTier.HIGH
    }

    private fun stepDownVideo(tier: VideoTier): VideoTier = when (tier) {
        VideoTier.OPTIMAL -> VideoTier.STANDARD
        VideoTier.STANDARD -> VideoTier.REDUCED
        VideoTier.REDUCED -> VideoTier.LOW
        VideoTier.LOW -> VideoTier.LOW
    }

    private fun stepUpVideo(tier: VideoTier): VideoTier = when (tier) {
        VideoTier.LOW -> VideoTier.REDUCED
        VideoTier.REDUCED -> VideoTier.STANDARD
        VideoTier.STANDARD -> VideoTier.OPTIMAL
        VideoTier.OPTIMAL -> VideoTier.OPTIMAL
    }
}
