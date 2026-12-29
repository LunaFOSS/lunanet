package com.lunanet.app

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

@Composable
internal fun MacVendorLookup(
    initial: String = "", openDatabases: (() -> Unit)? = null, close: () -> Unit,
) {
    var input by retain(initial) { mutableStateOf(initial) }
    Sheet("MAC vendor lookup", close) {
        Field("MAC address or prefix", input, placeholder = "e.g. 00:11:22:33:44:55") { input = it }
        Caption("Enter a MAC address or a 6, 7 or 9 digit hexadecimal prefix. Lookups stay on this device.")
        val digits = macDigits(input)
        if (digits != null) Panel { VendorResult(digits, standalone = true) }
        else if (input.isNotBlank()) Caption("Enter all 12 digits for a device, or just its prefix.")
        Panel {
            Line("MAC vendors", "Uses the IEEE lists in Offline databases.")
            Caption("The longest matching prefix identifies the registered organization. This may be the network adapter supplier or another company.")
            if (openDatabases != null) TextButton(openDatabases) { Text("Open offline databases") }
        }
    }
}

@Composable
internal fun MacVendorDetails(address: String) {
    val digits = macDigits(address)?.takeIf { it.length == 12 } ?: return
    VendorResult(digits, standalone = false)
}

private data class VendorReading(val match: MacVendor? = null, val issue: String = "")

@Composable
private fun VendorResult(digits: String, standalone: Boolean) {
    macCaution(digits)?.let { return Caption(it) }
    val app = LocalContext.current.applicationContext as? NetApplication ?: return
    val revision by app.databases.revision.collectAsStateWithLifecycle()
    val result = key(digits, revision) {
        produceState<VendorReading?>(null) {
            value = withContext(Dispatchers.IO) {
                val file = DatabaseSource.MAC.file(app.noBackupFilesDir)
                try {
                    if (file.isFile) VendorReading(MacVendorIndex(file).lookup(digits))
                    else VendorReading(issue = "Download or import MAC vendors to look up this prefix.")
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    VendorReading(issue = "Couldn’t read MAC vendors. Update or import the lists again.")
                }
            }
        }.value
    }
    if (result == null) {
        if (standalone) DelayedProgress()
        return
    }
    val match = result.match
    if (match == null) {
        if (standalone) Caption(result.issue.ifEmpty { "No matching registration in the installed lists." })
        return
    }
    if (standalone) {
        DetailField("Matched prefix", match.prefix)
        DetailField("Registry", "IEEE ${match.registry} · ${match.prefix.length * 4} bits")
    }
    when {
        match.organization.equals("Private", true) -> Caption("The registrant keeps its name private.")
        match.organization.equals("IEEE Registration Authority", true) ->
            Caption("IEEE manages this block. No more specific organization was found in the installed lists.")
        else -> DetailField(if ('\n' in match.organization) "Registrants" else "Registrant", match.organization)
    }
}
