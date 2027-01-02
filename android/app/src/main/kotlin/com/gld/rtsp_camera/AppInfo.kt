package com.gld.rtsp_camera

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.pm.PackageInfoCompat

internal class AppInfo(context: Context) {
    companion object {
        const val PROJECT = "void-soul/rtsp-camera"
        const val REPOSITORY = "https://github.com/$PROJECT"
    }

    private val info = context.packageManager.getPackageInfo(context.packageName, 0)
    val version = info.versionName ?: "?"
    val description = context.getString(R.string.help_version, version, PackageInfoCompat.getLongVersionCode(info))
}

internal fun Activity.openRepository() {
    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(AppInfo.REPOSITORY))) }
        .onFailure { copyUrl(AppInfo.REPOSITORY) }
}

internal fun Context.copyUrl(url: String) {
    if (url.isBlank()) return
    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("URL", url))
    Toast.makeText(this, url, Toast.LENGTH_SHORT).show()
}
