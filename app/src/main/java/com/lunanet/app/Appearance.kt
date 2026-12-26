package com.lunanet.app

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

@Composable
internal fun AppearanceSheet(app: NetApplication, cfg: Doc, close: () -> Unit) {
    val prefs = cfg.appearancePreferences()
    val mode = prefs["theme"] ?: "SYSTEM"
    val accent = prefs["accent"]?.takeUnless { it == "SYSTEM" && Build.VERSION.SDK_INT < 31 } ?: "TEAL"
    fun save(vararg updates: Pair<String, String?>) {
        app.save { current ->
            if (updates.all { (key, value) -> current.opt(key) == value }) current
            else current.change(*updates)
        }
    }
    // The controls stay reachable even at maximum zoom. Changing density in
    // the middle of a slider drag would also cancel the gesture.
    CompositionLocalProvider(LocalDensity provides (LocalUnscaledDensity.current ?: LocalDensity.current)) {
        Sheet("Appearance", close) {
            var editing by rememberMenuState<ColorSlot?>(null)
            PageColumns(first = {
                ThemePicker(mode) { save("theme" to it.name) }
                if (mode == "CUSTOM") {
                    val slots = ColorSlot.entries.filterNot { it == ColorSlot.SEED }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { Section("Colors") }
                        TextButton(enabled = slots.any { it.key in prefs },
                            onClick = { save(*slots.map { it.key to null }.toTypedArray()) }) { Text("Reset") }
                    }
                    ThemeSwatches(prefs, slots) { editing = it }
                } else {
                    AccentPicker(prefs, accent) { choice ->
                        if (choice == Accent.CUSTOM) editing = ColorSlot.SEED else save("accent" to choice.name)
                    }
                }
            }, second = {
                InterfaceSize((prefs.scaleFactor() * 100).roundToInt()) { percent ->
                    save("uiScale" to (percent / 100f).toString())
                }
            })
            editing?.let { slot ->
                ColorEditor(prefs, slot, close = { editing = null }) { hex ->
                    if (slot == ColorSlot.SEED) {
                        save("accent" to if (hex == null) "TEAL" else "CUSTOM", slot.key to hex)
                    } else save(slot.key to hex)
                    editing = null
                }
            }
        }
    }
}

private fun String.titleCase() = lowercase().replaceFirstChar { it.uppercase() }

@Composable
private fun ThemePicker(selected: String, choose: (ThemeMode) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 316.dp
        val label = MaterialTheme.typography.labelLarge
        val style = if (compact) label.copy(fontSize = 12.sp) else label
        val rowWidth = if (compact) 280.dp else 310.dp
        val columns = if (maxWidth < rowWidth * LocalDensity.current.fontScale) 2 else 4
        Column {
            Section("Theme")
            FlowRow(Modifier.fillMaxWidth().selectableGroup(),
                maxItemsInEachRow = columns,
                horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 8.dp)) {
                for (choice in ThemeMode.entries) {
                    FilterChip(selected = selected == choice.name, onClick = { choose(choice) },
                        label = { Text(choice.name.titleCase(), style = style) })
                }
            }
        }
    }
}

@Composable
private fun AccentPicker(prefs: Map<String, String>, accent: String, choose: (Accent) -> Unit) = Column {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
        Box(Modifier.weight(1f)) { Section("Accent color") }
        Text(accent.titleCase(), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
    }
    val choices = Accent.entries.filter { Build.VERSION.SDK_INT >= 31 || it != Accent.SYSTEM }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val capacity = (maxWidth / 48.dp).toInt().coerceAtLeast(1)
        val rows = (choices.size + capacity - 1) / capacity
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), maxItemsInEachRow = (choices.size + rows - 1) / rows,
            horizontalArrangement = Arrangement.SpaceEvenly) {
            for (choice in choices) {
                val swatch = rememberNetColors(prefs + ("accent" to choice.name)).primary
                val selected = choice.name == accent
                val icon = when {
                    choice == Accent.CUSTOM -> Icons.Outlined.Edit
                    selected -> Icons.Outlined.Check
                    choice == Accent.SYSTEM -> Icons.Outlined.Palette
                    else -> null
                }
                ColorChoice(choice.name.titleCase() + " accent", swatch, selected, icon) { choose(choice) }
            }
        }
    }
}

@Composable
private fun ThemeSwatches(prefs: Map<String, String>, slots: List<ColorSlot>, edit: (ColorSlot) -> Unit) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth >= 292.dp && LocalDensity.current.fontScale <= 1.3f) 2 else 1
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (group in slots.chunked(columns)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (slot in group) {
                        val color = slot.displayed(colors)
                        Row(Modifier.weight(1f).heightIn(min = 62.dp).clip(MaterialTheme.shapes.medium)
                            .background(colors.surfaceContainer).clickable(role = Role.Button) { edit(slot) }.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(Modifier.size(32.dp).background(color, CircleShape).border(1.dp, colors.outline, CircleShape))
                            Column(Modifier.weight(1f)) {
                                Text(slot.label, style = MaterialTheme.typography.labelLarge)
                                val auto = slot.key !in prefs && slot != ColorSlot.BACKGROUND
                                Text(if (auto) "Auto" else color.toArgb().colorHex(),
                                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InterfaceSize(saved: Int, save: (Int) -> Unit) {
    var percent by remember(saved) { mutableIntStateOf(saved) }
    var input by remember { mutableStateOf<String?>(null) }
    fun adjust(value: Int) {
        input = null
        percent = value.coerceIn(sizePercent)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { Section("Interface size") }
        CompactAction("Reset interface size", Icons.Outlined.RestartAlt, enabled = percent != 100 || input != null) {
            adjust(100)
            save(100)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        OutlinedTextField(value = input ?: percent.toString(), onValueChange = { text ->
            val digits = text.filter { it.isDigit() }.take(3)
            input = digits
            val next = digits.toIntOrNull()
            if (next != null && next in sizePercent) {
                percent = next
                save(next)
            }
        }, label = { Text("Size") }, suffix = { Text("%") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            isError = input?.let { (it.toIntOrNull() ?: 0) !in sizePercent } == true,
            modifier = Modifier.width(110.dp).onFocusChanged { if (!it.isFocused) input = null })
        Slider(value = percent.toFloat(), onValueChange = { adjust((it / 5).roundToInt() * 5) },
            valueRange = sizePercent.first.toFloat()..sizePercent.last.toFloat(), steps = (sizePercent.last - sizePercent.first) / 5 - 1,
            onValueChangeFinished = { save(percent) },
            modifier = Modifier.weight(1f).semantics { contentDescription = "Interface size" })
    }

    val apply by rememberUpdatedState(save)
    // Only the example resizes while pinching. Save once on release.
    Box(Modifier.fillMaxWidth().pointerInput(saved) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var live = percent.toFloat()
            val start = percent
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.count { it.pressed } >= 2) {
                    event.changes.forEach { it.consume() }
                    live = (live * event.calculateZoom()).coerceIn(sizePercent.first.toFloat(), sizePercent.last.toFloat())
                    adjust(live.roundToInt())
                }
            } while (event.changes.any { it.pressed })
            if (percent != start) apply(percent)
        }
    }) {
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density * percent / 100f, density.fontScale)) {
            AppearancePreview(MaterialTheme.colorScheme)
        }
    }
    Caption("Pinch the preview or enter 70–160%.")
}

@Composable
internal fun AppearancePreview(colors: ColorScheme, adjusted: Boolean = false) {
    val shape = MaterialTheme.shapes.medium
    Box(Modifier.fillMaxWidth().background(colors.background, shape)
        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).padding(10.dp)) {
        Row(Modifier.fillMaxWidth().background(colors.surfaceContainerLow, MaterialTheme.shapes.small).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(Icons.Outlined.Public, null, Modifier.size(24.dp), tint = colors.primary)
            Column(Modifier.weight(1f)) {
                Text("example.org", color = colors.onSurface, style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (adjusted) "Adjusted for contrast" else "TCP · Port 443", color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
