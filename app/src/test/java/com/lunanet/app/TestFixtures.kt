package com.lunanet.app

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Color
import javax.crypto.KeyGenerator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers

// Robolectric has no Android Keystore. Keep the normal encryption and file I/O paths.
internal fun Vault.useTestKey() {
    ReflectionHelpers.setField(this, "key\$delegate", lazyOf(KeyGenerator.getInstance("AES").generateKey()))
}

internal fun eventPage(event: Doc) = doc("events" to JSONArray().put(event))

internal fun History.recordEvent(event: Doc) = runBlocking { drain(eventPage(event)) }

// Use synthetic snapshots for UI-only tests that don't need to exercise storage.
internal val History.testState get() = state as MutableStateFlow<HistoryState>

internal fun Application.installSample(
    label: String,
    icon: Int? = null,
    tint: String? = null,
    pkg: String = "example.${label.lowercase()}",
): String {
    val pm = shadowOf(packageManager)
    pm.installPackage(PackageInfo().apply {
        packageName = pkg
        applicationInfo = ApplicationInfo().apply {
            packageName = pkg
            nonLocalizedLabel = label
        }
    })
    if (icon != null) {
        val drawable = requireNotNull(getDrawable(icon)).mutate()
        if (tint != null) drawable.setTint(Color.parseColor(tint))
        pm.setApplicationIcon(pkg, drawable)
    }
    return pkg
}

internal fun exampleServer() = doc("id" to "vpn", "kind" to "wg", "name" to "Zürich", "provider" to "Proton VPN",
    "allowed" to JSONArray(listOf("0.0.0.0/0")), "addresses" to JSONArray(listOf("10.0.0.2/32")), "dns" to JSONArray(listOf("10.0.0.1")))
