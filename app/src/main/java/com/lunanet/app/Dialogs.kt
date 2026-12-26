package com.lunanet.app

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun DecisionDialog(
    title: String, detail: String, confirm: String, close: () -> Unit, enabled: Boolean = true, accept: () -> Unit,
) {
    DialogBack(close)
    AlertDialog(onDismissRequest = close,
        properties = androidx.compose.ui.window.DialogProperties(securePolicy = LocalScreenshotPolicy.current),
        title = { Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 3,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
        text = {
            val scroll = rememberScrollState()
            Text(detail, Modifier.scrollbar(scroll).verticalScroll(scroll).padding(end = 10.dp))
        },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
        confirmButton = { Button(onClick = accept, enabled = enabled) { Text(confirm) } })
}

@Composable
internal fun StopDialog(app: NetApplication, close: () -> Unit, stop: () -> Unit) {
    DialogBack(close)
    val alwaysOn by app.alwaysOn.collectAsStateWithLifecycle()
    val lockdown by app.lockdown.collectAsStateWithLifecycle()
    val context = LocalContext.current
    AlertDialog(onDismissRequest = close, title = { Text("Stop Luna Net?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("VPNs, the firewall and monitoring will stop.")
                Text(if (lockdown) "Android will block internet access."
                    else "Apps can use regular internet again.")
                if (alwaysOn || lockdown) {
                    if (alwaysOn) Text("Turn off Always-on VPN to prevent a restart.")
                    TextButton(onClick = {
                        close()
                        try { context.startActivity(Intent(android.provider.Settings.ACTION_VPN_SETTINGS)) }
                        catch (_: Exception) { app.error.value = "Open VPN settings on your phone." }
                    }) { Text("Open Android VPN settings") }
                }
            }
        }, confirmButton = { Button(onClick = stop) { Text("Stop") } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}
