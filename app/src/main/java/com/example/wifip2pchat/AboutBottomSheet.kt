package com.example.wifip2pchat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.pm.PackageInfoCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton

/**
 * Displays LanVox brand overview, telemetry badges, offline P2P & crypto highlights,
 * structured build/device specs, and quick navigation to Safety Number verification.
 */
object AboutBottomSheet {

    fun show(context: Context) {
        CryptoManager.ensureInitialized(context)

        val dialog = BottomSheetDialog(context)
        val view = LayoutInflater.from(context).inflate(R.layout.bottom_sheet_about, null)
        dialog.setContentView(view)

        dialog.setOnShowListener {
            val sheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            sheet?.setBackgroundColor(Color.TRANSPARENT)
            sheet?.let {
                val behavior = BottomSheetBehavior.from(it)
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
                behavior.skipCollapsed = true
            }
        }

        view.findViewById<ImageView>(R.id.btnAboutClose).setOnClickListener {
            dialog.dismiss()
        }

        val (versionName, versionCode) = readAppVersion(context)
        view.findViewById<TextView>(R.id.tvAboutVersionBadge).text =
            context.getString(R.string.about_version_badge_fmt, versionName, versionCode)

        val androidOs = context.getString(
            R.string.about_spec_android_val_fmt,
            Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT.toString(),
            Build.VERSION.SDK_INT
        )
        val nodeId = DeviceIdentity.getId(context)
        val fingerprint = CryptoManager.getSelfFingerprintShort(context)

        view.findViewById<TextView>(R.id.tvAboutAndroidOs).text = androidOs
        view.findViewById<TextView>(R.id.tvAboutNodeId).text = nodeId
        view.findViewById<TextView>(R.id.tvAboutFingerprint).text = fingerprint

        val copySummary = context.getString(
            R.string.about_build_details_fmt,
            versionName,
            versionCode,
            context.packageName,
            Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT.toString(),
            Build.VERSION.SDK_INT,
            nodeId,
            fingerprint
        )

        view.findViewById<MaterialButton>(R.id.btnAboutEncryption).setOnClickListener {
            dialog.dismiss()
            EncryptionInfoBottomSheet.show(context, null, null)
        }

        view.findViewById<MaterialButton>(R.id.btnAboutCopyInfo).setOnClickListener {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("LanVox App Info", copySummary))
            Toast.makeText(context, R.string.about_copied_msg, Toast.LENGTH_SHORT).show()
        }

        dialog.show()
    }

    internal fun readAppVersion(context: Context): Pair<String, Long> = runCatching {
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(0L)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        val name = pkgInfo.versionName ?: "5.0"
        val code = PackageInfoCompat.getLongVersionCode(pkgInfo)
        name to code
    }.getOrDefault("5.0" to 5L)
}
