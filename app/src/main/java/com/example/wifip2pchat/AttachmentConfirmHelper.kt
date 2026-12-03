package com.example.wifip2pchat

import android.graphics.Typeface
import android.net.Uri
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Displays a confirmation sheet before sending photos, videos, or large audio files:
 *  - Original size
 *  - Estimated compressed size
 *  - Active Media Quality preset
 *  - "Send original" switch (default OFF unless preset is [MediaQuality.ORIGINAL])
 *
 * Documents, archives, animated GIFs, SVGs, and small compact audio files bypass this dialog
 * and send as picked without compression.
 */
object AttachmentConfirmHelper {

    fun confirmOrProceed(
        activity: AppCompatActivity,
        uri: Uri,
        onError: (String) -> Unit,
        onProceed: (picked: MediaCompressor.PickedMediaInfo, sendOriginal: Boolean) -> Unit
    ) {
        activity.lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) {
                MediaCompressor.inspectUri(activity.applicationContext, uri)
            }
            if (info == null) {
                onError(activity.getString(R.string.error_compression_skipped))
                return@launch
            }

            if (info.kind == AttachmentKind.OTHER) {
                if (info.originalBytes > Constants.MAX_FILE_TRANSFER_BYTES) {
                    onError(activity.getString(R.string.error_file_too_large_after_compress))
                    return@launch
                }
                onProceed(info, true)
                return@launch
            }

            showConfirmationDialog(activity, info, onError, onProceed)
        }
    }

    private fun showConfirmationDialog(
        activity: AppCompatActivity,
        info: MediaCompressor.PickedMediaInfo,
        onError: (String) -> Unit,
        onProceed: (picked: MediaCompressor.PickedMediaInfo, sendOriginal: Boolean) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        val padH = (20 * density).toInt()
        val padV = (12 * density).toInt()
        val fontDisplay = ResourcesCompat.getFont(activity, R.font.space_grotesk)
        val fontBody = ResourcesCompat.getFont(activity, R.font.plus_jakarta_sans)
        val fontMono = ResourcesCompat.getFont(activity, R.font.jetbrains_mono)
        val textPrimary = ContextCompat.getColor(activity, R.color.text_primary)
        val textSecondary = ContextCompat.getColor(activity, R.color.text_secondary)
        val cyan = ContextCompat.getColor(activity, R.color.brand_secondary)

        val quality = MediaQualityPrefs.getQuality(activity)
        val estimateQuality = if (quality == MediaQuality.ORIGINAL) MediaQuality.BALANCED else quality
        val estimatedBytes = MediaQualityPrefs.estimateCompressedBytes(
            kind = info.kind,
            originalBytes = info.originalBytes,
            durationMs = info.durationMs,
            quality = estimateQuality
        )

        val titleRes = when (info.kind) {
            AttachmentKind.IMAGE -> R.string.attach_confirm_title_photo
            AttachmentKind.VIDEO -> R.string.attach_confirm_title_video
            AttachmentKind.AUDIO_LARGE -> R.string.attach_confirm_title_audio
            AttachmentKind.OTHER -> R.string.attach_confirm_title_photo
        }
        val origSubRes = when (info.kind) {
            AttachmentKind.IMAGE -> R.string.attach_send_original_sub_photo
            AttachmentKind.VIDEO -> R.string.attach_send_original_sub_video
            AttachmentKind.AUDIO_LARGE -> R.string.attach_send_original_sub_audio
            AttachmentKind.OTHER -> R.string.attach_send_original_sub_photo
        }
        val compNoteRes = when (info.kind) {
            AttachmentKind.IMAGE -> R.string.attach_compressed_note_photo
            AttachmentKind.VIDEO -> R.string.attach_compressed_note_video
            AttachmentKind.AUDIO_LARGE -> R.string.attach_compressed_note_audio
            AttachmentKind.OTHER -> R.string.attach_compressed_note_photo
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, (4 * density).toInt())
        }

        val tvFilename = TextView(activity).apply {
            text = info.displayName
            textSize = 14f
            typeface = fontDisplay
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textPrimary)
            maxLines = 2
            setPadding(0, 0, 0, (10 * density).toInt())
        }
        container.addView(tvFilename)

        fun addMetricRow(label: String, value: String, highlight: Boolean = false) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (3 * density).toInt(), 0, (3 * density).toInt())
            }
            val tvL = TextView(activity).apply {
                text = label
                textSize = 12.5f
                typeface = fontBody
                setTextColor(textSecondary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvV = TextView(activity).apply {
                text = value
                textSize = 12.5f
                typeface = fontMono
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(if (highlight) cyan else textPrimary)
            }
            row.addView(tvL)
            row.addView(tvV)
            container.addView(row)
        }

        addMetricRow(
            activity.getString(R.string.attach_label_original_size),
            FileTransferTracker.formatBytesShort(info.originalBytes)
        )
        addMetricRow(
            activity.getString(R.string.attach_label_compressed_size),
            "~${FileTransferTracker.formatBytesShort(estimatedBytes)}",
            highlight = true
        )
        addMetricRow(
            activity.getString(R.string.attach_label_quality),
            activity.getString(MediaQualityPrefs.labelRes(quality))
        )

        val switchSendOriginal = SwitchMaterial(activity).apply {
            text = activity.getString(R.string.attach_switch_send_original)
            textSize = 14f
            typeface = fontDisplay
            setTextColor(textPrimary)
            minimumHeight = (48 * density).toInt()
            isChecked = (quality == MediaQuality.ORIGINAL)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (10 * density).toInt()
            }
        }
        container.addView(switchSendOriginal)

        val tvNote = TextView(activity).apply {
            textSize = 12f
            typeface = fontBody
            setTextColor(textSecondary)
            text = activity.getString(if (switchSendOriginal.isChecked) origSubRes else compNoteRes)
            setPadding(0, (2 * density).toInt(), 0, (4 * density).toInt())
        }
        container.addView(tvNote)

        switchSendOriginal.setOnCheckedChangeListener { _, isChecked ->
            tvNote.text = activity.getString(if (isChecked) origSubRes else compNoteRes)
        }

        MaterialAlertDialogBuilder(activity)
            .setTitle(titleRes)
            .setView(container)
            .setNegativeButton(R.string.attach_btn_cancel, null)
            .setPositiveButton(R.string.btn_send) { _, _ ->
                val sendOrig = switchSendOriginal.isChecked
                if (sendOrig && info.originalBytes > Constants.MAX_FILE_TRANSFER_BYTES) {
                    onError(activity.getString(R.string.error_file_too_large_after_compress))
                    return@setPositiveButton
                }
                onProceed(info, sendOrig)
            }
            .show()
    }
}
