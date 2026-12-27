package com.lunanet.app

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.QuestionMark
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class AppChoice(val label: String, val pkg: String, val system: Boolean)

@Suppress("DEPRECATION")
@Composable
internal fun rememberInstalledApps(app: Context = LocalContext.current.applicationContext, includeLuna: Boolean = false): List<AppChoice>? {
    val apps by produceState<List<AppChoice>?>(null, app, includeLuna) {
        value = withContext(Dispatchers.IO) {
            val pm = app.packageManager
            val installed = try { pm.getInstalledApplications(0) } catch (_: SecurityException) { emptyList() }
            installed.filter { includeLuna || it.packageName != app.packageName }.map {
                val label = try { it.loadLabel(pm).toString().lineSequence().first() } catch (_: SecurityException) { "" }
                AppChoice(label.ifBlank { it.packageName }, it.packageName, it.flags and ApplicationInfo.FLAG_SYSTEM != 0)
            }.sortedWith(compareBy({ it.system }, { it.label.lowercase() }, { it.pkg }))
        }
    }
    return apps
}

// Bounded, in-process only. A busy activity feed can have many rows for the same app.
private val icons = LruCache<String, ImageBitmap>(96)

@Composable
internal fun AppIcon(packageName: String, size: Dp = 32.dp) {
    if (packageName.isBlank() || packageName == "?") {
        Box(
            Modifier.size(size).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(25)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.QuestionMark, null, Modifier.size(size * 0.75f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val pm = LocalContext.current.packageManager
    key(packageName) {
        val image by produceState(icons.get(packageName), packageName, pm) {
            if (value == null) {
                value = withContext(Dispatchers.IO) {
                    icons.get(packageName) ?: try {
                        pm.getApplicationIcon(packageName).toBitmap(96, 96).asImageBitmap()
                            .also { icons.put(packageName, it) }
                    } catch (_: PackageManager.NameNotFoundException) { null }
                    catch (_: RuntimeException) { null }
                }
            }
        }
        val icon = image
        if (icon != null) Image(icon, null, Modifier.size(size))
        else Icon(Icons.Outlined.Widgets, null, Modifier.size(size), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
