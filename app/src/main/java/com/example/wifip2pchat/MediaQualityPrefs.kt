package com.example.wifip2pchat

import android.content.Context

/**
 * User-configurable media quality preset used as the default for outgoing
 * photos, videos, and large audio attachments.
 */
enum class MediaQuality(
    val key: String,
    val videoMaxShortEdgePx: Int,
    val videoBitrateBps: Int,
    val videoAudioBitrateBps: Int,
    val photoMaxLongEdgePx: Int,
    val photoJpegQuality: Int,
    val audioBitrateBps: Int
) {
    DATA_SAVER(
        key = "data_saver",
        videoMaxShortEdgePx = 480,
        videoBitrateBps = 1_100_000,
        videoAudioBitrateBps = 64_000,
        photoMaxLongEdgePx = 1080,
        photoJpegQuality = 75,
        audioBitrateBps = 48_000
    ),
    BALANCED(
        key = "balanced",
        videoMaxShortEdgePx = 720,
        videoBitrateBps = 2_000_000,
        videoAudioBitrateBps = 96_000,
        photoMaxLongEdgePx = 1600,
        photoJpegQuality = 80,
        audioBitrateBps = 64_000
    ),
    ORIGINAL(
        key = "original",
        videoMaxShortEdgePx = 720,
        videoBitrateBps = 2_400_000,
        videoAudioBitrateBps = 96_000,
        photoMaxLongEdgePx = 2048,
        photoJpegQuality = 85,
        audioBitrateBps = 64_000
    );

    companion object {
        fun fromKey(raw: String?): MediaQuality =
            entries.firstOrNull { it.key == raw } ?: BALANCED
    }
}

enum class AttachmentKind {
    IMAGE,
    VIDEO,
    AUDIO_LARGE,
    OTHER
}

object MediaQualityPrefs {

    private const val PREFS = "lanvox_media_prefs"
    private const val KEY_MEDIA_QUALITY = "media_quality"
    const val LARGE_AUDIO_THRESHOLD_BYTES = 2L * 1024L * 1024L

    fun getQuality(context: Context): MediaQuality {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MEDIA_QUALITY, MediaQuality.BALANCED.key)
        return MediaQuality.fromKey(raw)
    }

    fun setQuality(context: Context, quality: MediaQuality) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MEDIA_QUALITY, quality.key)
            .apply()
    }

    fun labelRes(quality: MediaQuality): Int = when (quality) {
        MediaQuality.DATA_SAVER -> R.string.media_quality_data_saver
        MediaQuality.BALANCED -> R.string.media_quality_balanced
        MediaQuality.ORIGINAL -> R.string.media_quality_original
    }

    fun showQualityPickerDialog(
        context: Context,
        onUpdated: ((MediaQuality) -> Unit)? = null
    ) {
        val current = getQuality(context)
        val presets = MediaQuality.entries
        val checkedIdx = presets.indexOf(current).coerceAtLeast(0)
        val labels = arrayOf(
            "${context.getString(R.string.media_quality_data_saver)}\n${context.getString(R.string.media_quality_data_saver_sub)}",
            "${context.getString(R.string.media_quality_balanced)}\n${context.getString(R.string.media_quality_balanced_sub)}",
            "${context.getString(R.string.media_quality_original)}\n${context.getString(R.string.media_quality_original_sub)}"
        )
        com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
            .setTitle(R.string.media_quality_dialog_title)
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = presets.getOrNull(which) ?: MediaQuality.BALANCED
                setQuality(context, chosen)
                dialog.dismiss()
                onUpdated?.invoke(chosen)
            }
            .setNegativeButton(R.string.attach_btn_cancel, null)
            .show()
    }

    fun classifyAttachment(mimeType: String?, fileName: String, sizeBytes: Long): AttachmentKind {
        val mime = mimeType?.lowercase().orEmpty()
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (mime.startsWith("image/") || ext in setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp")) {
            if (mime == "image/gif" || ext == "gif" || mime == "image/svg+xml" || ext == "svg") {
                return AttachmentKind.OTHER
            }
            return AttachmentKind.IMAGE
        }
        if (mime.startsWith("video/") || ext in setOf("mp4", "mov", "mkv", "webm", "3gp", "m4v", "avi")) {
            return AttachmentKind.VIDEO
        }
        val isWav = mime.contains("wav") || ext == "wav"
        val isAudio = mime.startsWith("audio/") || ext in setOf("wav", "mp3", "m4a", "aac", "flac", "ogg", "opus", "amr")
        if (isAudio && (isWav || sizeBytes > LARGE_AUDIO_THRESHOLD_BYTES)) {
            return AttachmentKind.AUDIO_LARGE
        }
        return AttachmentKind.OTHER
    }

    /**
     * Pure, deterministic compressed size estimator used in the attach confirmation sheet
     * and covered by unit tests.
     */
    fun estimateCompressedBytes(
        kind: AttachmentKind,
        originalBytes: Long,
        durationMs: Long,
        quality: MediaQuality
    ): Long {
        if (originalBytes <= 0L) return 0L
        if (quality == MediaQuality.ORIGINAL || kind == AttachmentKind.OTHER) {
            return originalBytes
        }
        return when (kind) {
            AttachmentKind.VIDEO -> {
                val estimated = if (durationMs > 0L) {
                    val totalBps = quality.videoBitrateBps.toDouble() + quality.videoAudioBitrateBps.toDouble()
                    ((totalBps * (durationMs / 1000.0)) / 8.0 * 1.05).toLong()
                } else {
                    val factor = if (quality == MediaQuality.DATA_SAVER) 0.18 else 0.30
                    (originalBytes * factor).toLong()
                }
                estimated.coerceAtLeast(minOf(originalBytes, 32_000L)).coerceAtMost(originalBytes)
            }
            AttachmentKind.IMAGE -> {
                val factor = if (quality == MediaQuality.DATA_SAVER) 0.08 else 0.12
                val capBytes = if (quality == MediaQuality.DATA_SAVER) 280_000L else 450_000L
                val floorBytes = if (quality == MediaQuality.DATA_SAVER) 45_000L else 65_000L
                val scaled = (originalBytes * factor).toLong()
                scaled.coerceIn(minOf(originalBytes, floorBytes), minOf(originalBytes, capBytes))
            }
            AttachmentKind.AUDIO_LARGE -> {
                val estimated = if (durationMs > 0L) {
                    ((quality.audioBitrateBps.toDouble() * (durationMs / 1000.0)) / 8.0 * 1.04).toLong()
                } else {
                    (originalBytes * 0.15).toLong()
                }
                estimated.coerceAtLeast(minOf(originalBytes, 8_000L)).coerceAtMost(originalBytes)
            }
            AttachmentKind.OTHER -> originalBytes
        }
    }

    /**
     * Pure "send original if not smaller" rule: compressed output is used only when it is
     * strictly positive and strictly smaller than the original byte size.
     */
    fun shouldUseCompressed(originalBytes: Long, compressedBytes: Long): Boolean =
        compressedBytes > 0L && (originalBytes <= 0L || compressedBytes < originalBytes)
}
