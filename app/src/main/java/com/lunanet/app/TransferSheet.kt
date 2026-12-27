package com.lunanet.app

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class TransferReview(val file: TransferCatalog, val current: Doc, val importing: Boolean) {
    val keptDevices = if (!importing || file.devices.isEmpty()) emptySet() else {
        val local = current.rows("devices").associateBy { it.id }
        file.devices.filter { local[it.id]?.sameSavedDevice(it) == true }.mapTo(hashSetOf()) { it.id }
    }
    var picked by mutableStateOf(file.all)
    val required by derivedStateOf { file.required(picked) }
    val selected by derivedStateOf { picked + required }
    var replace by mutableStateOf(false)
    var expanded by mutableStateOf(emptySet<String>())
    var error by mutableStateOf("")
    var password = false
}

internal class TransferVisit {
    val document = DocumentSlot()
    var export: TransferReview? = null
    var source by mutableStateOf<Uri?>(null)
    var imported by mutableStateOf<TransferReview?>(null)
    var progress by mutableStateOf("")
    var error by mutableStateOf("")
    var result by mutableStateOf("")

    fun read(app: NetApplication, uri: Uri, password: String) {
        progress = "Opening backup…"
        error = ""
        app.work(
            onError = { progress = ""; error = it },
            failureMessage = "Couldn’t open this backup. Check the file and password.",
        ) {
            val file = TransferCatalog.open(app.readDocument(uri, 48_000_000), password)
            val review = TransferReview(file, requireNotNull(app.settings.value), importing = true)
            withContext(Dispatchers.Main) {
                imported = review
                source = null
                progress = ""
            }
        }
    }

    fun write(app: NetApplication, uri: Uri, review: TransferReview, password: String) {
        val selection = review.selected
        progress = "Saving encrypted backup…"
        review.error = ""
        app.work(
            onError = { progress = ""; review.error = it },
            failureMessage = "Couldn’t save the backup. Check the location and available space.",
        ) {
            val bytes = review.file.exportSettings(password, selection)
            requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
            withContext(Dispatchers.Main) {
                result = "Encrypted backup saved"
                progress = ""
            }
        }
    }

    fun apply(app: NetApplication, review: TransferReview) {
        val chosen = review.selected
        val replace = review.replace
        val network = chosen.any { it in review.file.network }
        val hasTails = review.file.links.any { it.isTail && it.id in chosen }
        progress = "Importing settings…"
        review.error = ""
        app.save(onSaved = {
            imported = null
            progress = ""
            result = if (hasTails) "Settings imported. Sign in to the imported Tailscale networks." else "Settings imported"
        }, onError = {
            progress = ""
            review.error = it
        }) { current ->
            if (current !== review.current) throw InvalidSettings("Settings changed. Open the file again to review them.")
            if (network && (app.serviceStarted || app.enrolling.value.isNotBlank())) {
                throw InvalidSettings("Stop Luna Net and finish any Tailscale sign-in first.")
            }
            current.restoreSettings(review.file, chosen, replace)
        }
    }
}

@Composable
internal fun TransferSheet(app: NetApplication, cfg: Doc, visit: TransferVisit, close: () -> Unit) {
    val documents = LocalDocuments.current
    Sheet("Export and import", close) {
        var exporting by rememberMenuState<Doc?>(null, initial = visit.export?.current)
        if (visit.result.isNotEmpty()) Text(visit.result, color = MaterialTheme.colorScheme.primary)
        Panel {
            Line("Export settings", "Choose what to save", Icons.Outlined.FileUpload, {
                visit.result = ""
                exporting = cfg
            })
            HorizontalDivider()
            Line("Import settings", "Review an encrypted backup", Icons.Outlined.FileDownload, {
                documents.read { uri ->
                    visit.error = ""
                    visit.result = ""
                    visit.source = uri
                }
            })
        }
        Caption("Activity records, device permissions, app lock and Tailscale sign-ins stay on this phone.")

        val busy = visit.progress.isNotEmpty()
        val export = exporting?.let { snapshot ->
            val prepared by produceState(visit.export, snapshot) {
                if (value == null) value = withContext(Dispatchers.Default) {
                    TransferReview(TransferCatalog(snapshot), snapshot, importing = false)
                }
            }
            prepared
        }
        SideEffect { visit.export = export }
        val review = visit.imported ?: export
        if ((exporting != null || review != null) && visit.result.isEmpty()) {
            val title = if (review?.importing == true) "Import settings" else "Export settings"
            SheetFrame(title, close = {
                if (!busy) {
                    visit.imported = null
                    exporting = null
                }
            }) {
                if (review == null) {
                    Page { DelayedProgress() }
                    return@SheetFrame
                }
                key(review) {
                    var passwordOpen by rememberMenuState(false, initial = review.password)
                    SideEffect { review.password = passwordOpen }
                    TransferChoices(app, review, busy, protect = { passwordOpen = true }, apply = { visit.apply(app, review) })
                    if (passwordOpen) {
                        PasswordSheet(true, busy, review.error, { passwordOpen = false }) { password ->
                            documents.write("LunaNet-settings-${LocalDate.now()}.backup") { uri ->
                                visit.write(app, uri, review, password)
                            }
                        }
                    }
                }
            }
        } else if (export != null) {
            SideEffect { exporting = null }
        }
        visit.source?.let { uri ->
            PasswordSheet(false, busy, visit.error, { visit.source = null }) { visit.read(app, uri, it) }
        }
        if (busy) {
            DialogBack {}
            AlertDialog(onDismissRequest = {},
                properties = androidx.compose.ui.window.DialogProperties(securePolicy = LocalScreenshotPolicy.current),
                title = { Text(visit.progress) }, text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
                confirmButton = {})
        }
    }
}

@Composable
private fun PasswordSheet(exporting: Boolean, busy: Boolean, error: String, close: () -> Unit, submit: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    Sheet(if (exporting) "Protect backup" else "Open backup", close) {
        if (exporting) Caption("Use at least 12 characters. You’ll need this password to import the file.")
        Field("Password", password, secret = true) { password = it }
        if (exporting) Field("Confirm password", confirm, secret = true) { confirm = it }
        if (error.isNotBlank()) RuleWarning(error)
        MainButton(if (exporting) "Choose where to save" else "Review settings",
            enabled = !busy && password.isNotEmpty() && (!exporting || password.length >= 12 && password == confirm)) {
            submit(password)
        }
    }
}

@Composable
private fun ColumnScope.TransferChoices(app: NetApplication, review: TransferReview, busy: Boolean,
    protect: () -> Unit, apply: () -> Unit) {
    var confirm by rememberMenuState(false)
    val phase by app.phase.collectAsStateWithLifecycle()
    val enrolling by app.enrolling.collectAsStateWithLifecycle()
    val network = review.selected.any { it in review.file.network }
    val running = review.importing && network && (phase != Phase.OFF || enrolling.isNotEmpty())
    FilterSheetContent(actions = {
        MainButton(when {
            !review.importing -> "Continue"
            review.replace -> "Replace setup…"
            else -> "Import selected"
        }, enabled = !busy && !running && review.selected.isNotEmpty()) {
            when {
                !review.importing -> protect()
                review.replace -> confirm = true
                else -> apply()
            }
        }
    }) {
        TransferSelection(review, running)
    }
    if (confirm) {
        DecisionDialog("Replace network setup?",
            "This removes this phone’s profiles, rules, saved VPNs and Tailscale sign-ins. Activity stays on this phone.",
            "Replace setup", { confirm = false }) {
            confirm = false
            apply()
        }
    }
}
