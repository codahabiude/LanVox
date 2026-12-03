package com.example.wifip2pchat

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure JVM unit tests for LanVox audio/video optimization, media quality classification,
 * compressed-size estimation, "send original if not smaller" guard, Opus SDP editing,
 * voice-note codec selection, and adaptive call quality hysteresis.
 */
class LanVoxMediaTest {

    @Test
    fun testShouldUseCompressedRejectsLargerEqualOrZeroOutputs() {
        val original = 5_000_000L
        assertTrue(MediaQualityPrefs.shouldUseCompressed(original, 450_000L))
        assertTrue(MediaQualityPrefs.shouldUseCompressed(original, original - 1L))
        assertFalse(MediaQualityPrefs.shouldUseCompressed(original, original))
        assertFalse(MediaQualityPrefs.shouldUseCompressed(original, original + 1024L))
        assertFalse(MediaQualityPrefs.shouldUseCompressed(original, 0L))
        assertFalse(MediaQualityPrefs.shouldUseCompressed(original, -5L))
    }

    @Test
    fun testEstimateCompressedBytesScalesByKindAndPreset() {
        // 100 MB, 60-second camera video
        val origVideo = 100L * 1024L * 1024L
        val saverVideo = MediaQualityPrefs.estimateCompressedBytes(
            AttachmentKind.VIDEO, origVideo, 60_000L, MediaQuality.DATA_SAVER
        )
        val balancedVideo = MediaQualityPrefs.estimateCompressedBytes(
            AttachmentKind.VIDEO, origVideo, 60_000L, MediaQuality.BALANCED
        )
        val origPresetVideo = MediaQualityPrefs.estimateCompressedBytes(
            AttachmentKind.VIDEO, origVideo, 60_000L, MediaQuality.ORIGINAL
        )

        assertTrue("Data saver estimate ($saverVideo) should be < Balanced ($balancedVideo)", saverVideo < balancedVideo)
        assertTrue("Balanced estimate ($balancedVideo) should fit well inside 10–30 MB for 60s", balancedVideo in 10_000_000L..25_000_000L)
        assertEquals(origVideo, origPresetVideo)

        // 6 MB camera photo
        val origPhoto = 6L * 1024L * 1024L
        val saverPhoto = MediaQualityPrefs.estimateCompressedBytes(
            AttachmentKind.IMAGE, origPhoto, 0L, MediaQuality.DATA_SAVER
        )
        val balancedPhoto = MediaQualityPrefs.estimateCompressedBytes(
            AttachmentKind.IMAGE, origPhoto, 0L, MediaQuality.BALANCED
        )
        assertTrue(saverPhoto < balancedPhoto)
        assertTrue(balancedPhoto <= 500_000L)

        // Documents & OTHER never compressed
        val docBytes = 12L * 1024L * 1024L
        assertEquals(
            docBytes,
            MediaQualityPrefs.estimateCompressedBytes(AttachmentKind.OTHER, docBytes, 0L, MediaQuality.DATA_SAVER)
        )
        assertEquals(0L, MediaQualityPrefs.estimateCompressedBytes(AttachmentKind.VIDEO, 0L, 60_000L, MediaQuality.BALANCED))
    }

    @Test
    fun testClassifyAttachmentSkipsDocsGifsSvgsAndSmallCompactAudio() {
        assertEquals(AttachmentKind.IMAGE, MediaQualityPrefs.classifyAttachment("image/jpeg", "IMG_01.jpg", 6_000_000L))
        assertEquals(AttachmentKind.IMAGE, MediaQualityPrefs.classifyAttachment(null, "photo.HEIC", 4_000_000L))
        assertEquals(AttachmentKind.OTHER, MediaQualityPrefs.classifyAttachment("image/gif", "anim.gif", 3_000_000L))
        assertEquals(AttachmentKind.OTHER, MediaQualityPrefs.classifyAttachment("image/svg+xml", "diagram.svg", 100_000L))

        assertEquals(AttachmentKind.VIDEO, MediaQualityPrefs.classifyAttachment("video/mp4", "VID_01.mp4", 120_000_000L))
        assertEquals(AttachmentKind.VIDEO, MediaQualityPrefs.classifyAttachment(null, "clip.mov", 40_000_000L))

        // Uncompressed WAV is offered compression even below 2 MB; compact MP3/AAC only above 2 MB
        assertEquals(AttachmentKind.AUDIO_LARGE, MediaQualityPrefs.classifyAttachment("audio/wav", "recording.wav", 500_000L))
        assertEquals(AttachmentKind.AUDIO_LARGE, MediaQualityPrefs.classifyAttachment("audio/mpeg", "podcast.mp3", 5_000_000L))
        assertEquals(AttachmentKind.OTHER, MediaQualityPrefs.classifyAttachment("audio/mpeg", "ringtone.mp3", 900_000L))

        // Archives and documents stay untouched
        assertEquals(AttachmentKind.OTHER, MediaQualityPrefs.classifyAttachment("application/pdf", "notes.pdf", 8_000_000L))
        assertEquals(AttachmentKind.OTHER, MediaQualityPrefs.classifyAttachment("application/zip", "archive.zip", 35_000_000L))
    }

    @Test
    fun testTuneOpusSdpUpdatesExistingFmtpAndInsertsMissingLinesPreservingCrLf() {
        val offerSdp = listOf(
            "v=0",
            "o=- 12345 2 IN IP4 192.168.1.2",
            "s=-",
            "t=0 0",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111 0",
            "c=IN IP4 0.0.0.0",
            "a=rtpmap:111 opus/48000/2",
            "a=fmtp:111 minptime=10;useinbandfec=0;stereo=1",
            "a=rtpmap:0 PCMU/8000",
            "m=video 9 UDP/TLS/RTP/SAVPF 96",
            "a=rtpmap:96 H264/90000"
        ).joinToString("\r\n") + "\r\n"

        val tuned = SdpMediaOptimizer.tuneOpusSdp(offerSdp, maxAverageBitrateBps = 24_000, ptimeMs = 20)
        assertTrue("Expected CRLF line endings preserved", tuned.contains("\r\n"))

        val fmtpLine = tuned.split("\r\n").first { it.startsWith("a=fmtp:111 ") }
        assertTrue(fmtpLine.contains("maxaveragebitrate=24000"))
        assertTrue(fmtpLine.contains("useinbandfec=1"))
        assertTrue(fmtpLine.contains("usedtx=1"))
        assertTrue(fmtpLine.contains("stereo=0"))
        assertTrue(fmtpLine.contains("sprop-stereo=0"))
        assertTrue(tuned.contains("a=ptime:20\r\n"))
        // Video section untouched
        assertTrue(tuned.contains("m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=rtpmap:96 H264/90000"))
    }

    @Test
    fun testTuneOpusSdpInsertsFmtpWhenAbsent() {
        val noFmtpSdp = listOf(
            "v=0",
            "m=audio 9 RTP/SAVPF 109",
            "a=rtpmap:109 opus/48000/2"
        ).joinToString("\n")

        val tuned = SdpMediaOptimizer.tuneOpusSdp(noFmtpSdp, maxAverageBitrateBps = 32_000, ptimeMs = 20)
        assertTrue(tuned.contains("a=fmtp:109 "))
        assertTrue(tuned.contains("maxaveragebitrate=32000"))
        assertTrue(tuned.contains("useinbandfec=1"))
        assertTrue(tuned.contains("usedtx=1"))
        assertTrue(tuned.contains("a=ptime:20"))
    }

    @Test
    fun testAdaptiveCallQualityHysteresisDegradesAndRecoversSmoothly() {
        val controller = AdaptiveCallQualityController(
            degradeSampleThreshold = 2,
            recoverSampleThreshold = 4,
            initialQuality = MediaQuality.BALANCED
        )
        assertEquals(AdaptiveCallQualityController.AudioTier.BALANCED, controller.currentAudioTier)
        assertEquals(AdaptiveCallQualityController.VideoTier.STANDARD, controller.currentVideoTier)

        // Single loss spike must NOT downgrade immediately (hysteresis)
        val firstBad = controller.evaluate(packetLossFraction = 0.08, rttMs = 70.0)
        assertFalse(firstBad.audioChanged)
        assertFalse(firstBad.videoChanged)
        assertEquals(AdaptiveCallQualityController.VideoTier.STANDARD, controller.currentVideoTier)

        // Neutral sample resets bad streak
        controller.evaluate(packetLossFraction = 0.025, rttMs = 120.0)
        val badAfterNeutral = controller.evaluate(packetLossFraction = 0.08, rttMs = 70.0)
        assertFalse(badAfterNeutral.videoChanged)

        // Two consecutive bad samples trigger single step downgrade (STANDARD -> REDUCED, BALANCED -> LOW)
        val degraded = controller.evaluate(packetLossFraction = 0.06, rttMs = 210.0)
        assertTrue(degraded.audioChanged)
        assertTrue(degraded.videoChanged)
        assertEquals(AdaptiveCallQualityController.AudioTier.LOW, degraded.audioTier)
        assertEquals(AdaptiveCallQualityController.VideoTier.REDUCED, degraded.videoTier)

        // Recovery requires 4 consecutive healthy samples
        repeat(3) {
            val mid = controller.evaluate(packetLossFraction = 0.005, rttMs = 45.0)
            assertFalse(mid.videoChanged)
        }
        val recovered = controller.evaluate(packetLossFraction = 0.005, rttMs = 45.0)
        assertTrue(recovered.audioChanged)
        assertTrue(recovered.videoChanged)
        assertEquals(AdaptiveCallQualityController.AudioTier.BALANCED, recovered.audioTier)
        assertEquals(AdaptiveCallQualityController.VideoTier.STANDARD, recovered.videoTier)
    }

    @Test
    fun testVoiceNoteCodecSelectionAndFallbacks() {
        // Android 10+ with Opus + HE-AAC selects Opus/OGG first, followed by HE-AAC then AAC
        val api30Chain = VoiceNoteManager.buildCandidateSpecs(
            sdkInt = Build.VERSION_CODES.R,
            hasOpusEncoder = true,
            hasHeAacEncoder = true
        )
        assertEquals(3, api30Chain.size)
        assertEquals("ogg", api30Chain[0].fileExtension)
        assertEquals("audio/ogg", api30Chain[0].mimeType)
        assertEquals(16_000, api30Chain[0].sampleRateHz)
        assertEquals(24_000, api30Chain[0].bitrateBps)
        assertEquals(1, api30Chain[0].channels)
        assertEquals("HE-AAC/M4A", api30Chain[1].label)
        assertEquals("AAC/M4A", api30Chain[2].label)

        // Android 8 (API 26) falls back to HE-AAC/M4A even if device lists Opus
        val api26Top = VoiceNoteManager.selectVoiceCodecSpec(
            sdkInt = Build.VERSION_CODES.O,
            hasOpusEncoder = true,
            hasHeAacEncoder = true
        )
        assertEquals("m4a", api26Top.fileExtension)
        assertEquals("audio/mp4", api26Top.mimeType)
        assertEquals(24_000, api26Top.bitrateBps)

        // Device without Opus or HE-AAC uses plain 16 kHz mono 28 kbps AAC
        val plainTop = VoiceNoteManager.selectVoiceCodecSpec(
            sdkInt = Build.VERSION_CODES.Q,
            hasOpusEncoder = false,
            hasHeAacEncoder = false
        )
        assertEquals("m4a", plainTop.fileExtension)
        assertEquals(28_000, plainTop.bitrateBps)

        assertEquals("audio/ogg", VoiceNoteManager.mimeTypeForVoiceFile(File("voice_note_120000.ogg")))
        assertEquals("audio/mp4", VoiceNoteManager.mimeTypeForVoiceFile(File("voice_note_120000.m4a")))
    }
}
