package com.lunanet.app

import android.content.pm.PackageManager

internal data class InstalledRelease(
    val version: String,
    val build: Long,
    val installed: Long,
    val updated: Long,
) {
    // A flow can wait for a decision or finish while the app is being
    // replaced. Never attribute an earlier event to a later installation.
    fun presentAt(time: Long) = updated > 0 && maxOf(updated, installed) <= time
    val updateTime get() = updated.takeIf { installed > 0 && it > installed }
}

@Suppress("DEPRECATION")
internal fun PackageManager.installedRelease(pkg: String): InstalledRelease? = try {
    val info = getPackageInfo(pkg, 0)
    InstalledRelease(info.versionName.orEmpty().take(128), info.longVersionCode, info.firstInstallTime, info.lastUpdateTime)
} catch (_: PackageManager.NameNotFoundException) {
    null
} catch (_: RuntimeException) {
    // Visibility restrictions or an unavailable package service must never
    // stop the history writer.
    null
}
