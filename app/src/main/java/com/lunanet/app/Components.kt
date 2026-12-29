package com.lunanet.app

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForwardIos
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ActionTooltip(label: String, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
        content = content,
    )
}

@Composable
internal fun CompactAction(
    label: String, icon: ImageVector, enabled: Boolean = true, active: Boolean = false,
    toggled: Boolean? = null, onClick: () -> Unit,
) {
    ActionTooltip(label) {
        val colors = MaterialTheme.colorScheme
        IconButton(onClick = onClick, enabled = enabled,
            modifier = if (toggled == null) Modifier else Modifier.semantics { selected = toggled },
            colors = if (toggled == true) IconButtonDefaults.filledIconButtonColors()
                else IconButtonDefaults.iconButtonColors()) {
            Icon(icon, label, Modifier.size(22.dp),
                tint = if (active && enabled && toggled != true) colors.primary else LocalContentColor.current)
        }
    }
}

@Composable
internal fun Section(name: String) {
    Text(name, Modifier.revealSetting(name).padding(top = 10.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
internal fun Caption(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun Line(label: String, detail: String = "", icon: ImageVector? = null, onClick: (() -> Unit)? = null,
    leading: @Composable (() -> Unit)? = null, description: String = "", action: @Composable (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().revealSetting(label).heightIn(min = 52.dp).then(if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick))
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (leading != null) leading() else if (icon != null) Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            if (detail.isNotEmpty()) {
                Spacer(Modifier.height(3.dp))
                Caption(detail)
            }
            if (description.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (action != null) action() else if (onClick != null)
            Icon(Icons.AutoMirrored.Outlined.ArrowForwardIos, null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun SearchField(title: String, query: String, edit: (String) -> Unit) {
    Field(title, query, trailingIcon = if (query.isEmpty()) null else ({
        CompactAction("Clear search", Icons.Outlined.Clear) { edit("") }
    }), edit = edit)
}

@Composable
internal fun NumberField(label: String, text: String, set: (String) -> Unit) {
    OutlinedTextField(text, { if (it.length <= 19 && it.all { c -> c in '0'..'9' }) set(it) },
        label = { Text(label) }, modifier = Modifier.fillMaxWidth(), singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
}

@Composable
internal fun Field(title: String, value: String, lines: Int = 1, secret: Boolean = false, placeholder: String? = null,
    trailingIcon: @Composable (() -> Unit)? = null, edit: (String) -> Unit) {
    OutlinedTextField(value, edit, Modifier.fillMaxWidth(), label = { Text(title) }, maxLines = lines,
        trailingIcon = trailingIcon,
        placeholder = if (placeholder == null) null else ({ Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) }),
        singleLine = lines == 1, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = if (secret)
            KeyboardType.Password else KeyboardType.Text),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
}

@Composable
internal fun HelpButton(title: String, icon: ImageVector = Icons.Outlined.Info, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberMenuState(false)
    CompactAction(title, icon) { open = true }
    if (!open) return
    val close = { open = false }
    DialogBack(close)
    AlertDialog(
        onDismissRequest = close,
        properties = DialogProperties(securePolicy = LocalScreenshotPolicy.current),
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = {
            val scroll = rememberScrollState()
            Column(Modifier.scrollbar(scroll).verticalScroll(scroll).padding(end = 12.dp), content = content)
        },
        confirmButton = { TextButton(onClick = close) { Text("Done") } },
    )
}

@Composable
internal fun Pick(title: String, selected: String, options: Map<String, String>, hint: String = "",
    searchable: Boolean = options.size > 8, placeholder: String? = null, choose: (String) -> Unit) {
    var show by rememberMenuState(false)
    Line(title, placeholder ?: options[selected] ?: "Unavailable", onClick = { show = true }) {
        Icon(Icons.Outlined.ExpandMore, title)
    }
    if (show) PickOptions(title, selected.takeIf { placeholder == null }, options, hint, searchable,
        close = { show = false }, choose = choose)
}

@Composable
internal fun PickOptions(
    title: String, selected: String?, options: Map<String, String>, hint: String = "",
    searchable: Boolean = options.size > 8, close: () -> Unit, choose: (String) -> Unit,
) {
    val option: @Composable (Map.Entry<String, String>) -> Unit = { (id, name) ->
        Line(name, onClick = { close(); choose(id) }) {
            RadioButton(selected == id, onClick = null)
        }
    }
    if (searchable) {
        SheetFrame(title, close) {
            var query by remember { mutableStateOf("") }
            val matches = remember(query, options) { options.entries.filter { it.value.contains(query.trim(), true) } }
            Column(Modifier.padding(horizontal = 18.dp)) {
                if (hint.isNotEmpty()) Caption(hint)
                Field("Search", query) { query = it }
                if (matches.isEmpty()) Caption("No matches")
            }
            key(query) {
                SheetList { items(matches, key = { it.key }) { option(it) } }
            }
        }
        return
    }
    DialogBack(close)
    Dialog(onDismissRequest = close,
        properties = DialogProperties(securePolicy = LocalScreenshotPolicy.current)) {
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                if (hint.isNotEmpty()) Caption(hint)
                if (options.isEmpty()) Caption("No matches")
                ScrollList(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(end = 14.dp)) {
                    items(options.entries.toList()) { option(it) }
                }
            }
        }
    }
}

@Composable
internal fun DelayedProgress() {
    // Fast results appear immediately, without a one-frame progress animation.
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(150)
        visible = true
    }
    if (visible) LinearProgressIndicator(Modifier.fillMaxWidth())
}

@Composable
internal fun Toggle(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().revealSetting(title).heightIn(min = 52.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange)
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            if (detail.isNotEmpty()) {
                Spacer(Modifier.height(3.dp))
                Caption(detail)
            }
        }
        Switch(checked, null)
    }
}

@Composable
internal fun MainButton(label: String, enabled: Boolean = true, icon: ImageVector? = null, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth().revealSetting(label).heightIn(min = 50.dp),
        shape = MaterialTheme.shapes.medium, contentPadding = PaddingValues(14.dp)) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(label, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
internal fun CopyAddress(label: String, address: String, detail: String = address) {
    val context = LocalContext.current
    Line(label, detail) {
        CompactAction("Copy $label", Icons.Outlined.ContentCopy) {
            val message = try {
                val clip = ClipData.newPlainText(label, address)
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                if (Build.VERSION.SDK_INT < 33) "Copied" else null
            } catch (_: RuntimeException) {
                "Couldn’t copy this address."
            }
            if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
}
