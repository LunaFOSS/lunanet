@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.lunanet.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import java.util.Locale
import kotlin.math.round

internal fun Int.colorHex() = String.format(Locale.ROOT, "#%06X", this and 0xFFFFFF)

@Stable
internal class ColorDraft(initial: Int) {
    var color by mutableIntStateOf(initial)
        private set
    var hex by mutableStateOf(initial.colorHex())
        private set
    var valid by mutableStateOf(true)
        private set
    var hue by mutableFloatStateOf(0f)
        private set
    var saturation by mutableFloatStateOf(0f)
        private set
    var lightness by mutableFloatStateOf(0f)
        private set

    init { readColor(initial) }

    private fun readColor(value: Int) {
        color = value
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(value, hsl)
        // A gray has no hue. Keep the previous one until the user adds saturation.
        if (hsl[1] != 0f) hue = hsl[0]
        saturation = hsl[1]
        lightness = hsl[2]
    }

    fun type(value: String) {
        hex = value
        val digits = value.trim().removePrefix("#")
        valid = (digits.length == 3 || digits.length == 6) && digits.all { it.digitToIntOrNull(16) != null }
        if (!valid) return
        val rgb = if (digits.length == 3) digits.map { "$it$it" }.joinToString("") else digits
        readColor(rgb.toInt(16) or 0xff000000.toInt())
    }

    fun adjust(hue: Float = this.hue, saturation: Float = this.saturation, lightness: Float = this.lightness) {
        this.hue = hue
        this.saturation = saturation
        this.lightness = lightness
        color = ColorUtils.HSLToColor(floatArrayOf(hue, saturation, lightness))
        hex = color.colorHex()
        valid = true
    }
}

private val presets = listOf(
    "Black" to Color.Black.toArgb(), "Charcoal" to 0xff26292e.toInt(), "Gray" to 0xff77797e.toInt(),
    "Paper" to 0xfff6f2e9.toInt(), "White" to Color.White.toArgb(),
    "Red" to 0xffcc4343.toInt(), "Orange" to 0xffdc6f22.toInt(), "Amber" to 0xffce9414.toInt(),
    "Green" to 0xff408443.toInt(), "Teal" to 0xff00857b.toInt(),
    "Blue" to 0xff3277c8.toInt(), "Indigo" to 0xff575dc3.toInt(), "Violet" to 0xff9353b6.toInt(),
    "Rose" to 0xffc74679.toInt(), "Slate" to 0xff607481.toInt(),
)

@Composable
internal fun ColorChoice(
    label: String, color: Color, selected: Boolean, icon: ImageVector? = null, choose: () -> Unit,
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        Box(Modifier.size(48.dp).clip(CircleShape)
            .selectable(selected, role = Role.RadioButton, onClick = choose)
            .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(40.dp)
                .then(if (selected) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier)
                .padding(4.dp).background(color, CircleShape)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape), contentAlignment = Alignment.Center) {
                if (icon != null || selected) Icon(icon ?: Icons.Outlined.Check, null, Modifier.size(18.dp), tint = color.ink())
            }
        }
    }
}

@Composable
internal fun ColorEditor(
    prefs: Map<String, String>, slot: ColorSlot, close: () -> Unit, apply: (String?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val draft = retain(slot) { ColorDraft((prefs.color(slot) ?: slot.displayed(colors)).toArgb()) }
    val candidate = prefs + (slot.key to draft.color.colorHex())
    val preview = rememberNetColors(if (slot == ColorSlot.SEED) candidate + ("accent" to "CUSTOM") else candidate)
    Sheet(slot.label, close, titleAction = {
        TextButton(onClick = { apply(draft.color.colorHex()) }, enabled = draft.valid) { Text("Apply") }
    }) {
        AppearancePreview(preview, adjusted = slot.displayed(preview).toArgb() != draft.color)
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), maxItemsInEachRow = 5, horizontalArrangement = Arrangement.SpaceEvenly) {
            for ((name, color) in presets) {
                ColorChoice(name, Color(color), draft.valid && color == draft.color) { draft.type(color.colorHex()) }
            }
        }
        ColorPicker(draft)
        TextButton(onClick = { apply(null) }) {
            Text(when (slot) {
                ColorSlot.SEED -> "Use teal"
                ColorSlot.BACKGROUND -> "Reset background"
                else -> "Use automatic color"
            })
        }
    }
}

@Composable
private fun ColorPicker(draft: ColorDraft) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(8.dp))
                .background(Color(draft.color)))
            Spacer(Modifier.width(12.dp))
            OutlinedTextField(
                value = draft.hex,
                onValueChange = { draft.type(it) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                isError = !draft.valid, placeholder = { Text("#RRGGBB") },
                label = { Text("Hex") }, singleLine = true, modifier = Modifier.weight(1f),
            )
        }
        val hues = remember { (0..6).map { Color.hsl(it * 60f, 1f, .5f) } }
        ColorSlider("Hue", draft.hue, hues, 360f) { draft.adjust(hue = it) }
        ColorSlider("Saturation", draft.saturation, listOf(
            Color.hsl(draft.hue, 0f, draft.lightness), Color.hsl(draft.hue, 1f, draft.lightness),
        )) { draft.adjust(saturation = it) }
        ColorSlider("Lightness", draft.lightness, listOf(
            Color.Black, Color.hsl(draft.hue, draft.saturation, .5f), Color.White,
        )) { draft.adjust(lightness = it) }
    }
}

@Composable
private fun ColorSlider(label: String, value: Float, colors: List<Color>, maximum: Float = 1f, onChange: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
        val number = if (maximum == 360f) "${round(value).toInt()}°" else "${round(value * 100).toInt()}%"
        Text(number, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Slider(value, onChange, Modifier.semantics { contentDescription = label }, valueRange = 0f..maximum,
        track = {
            val stops = if (LocalLayoutDirection.current == LayoutDirection.Rtl) colors.asReversed() else colors
            Box(Modifier.fillMaxWidth().height(16.dp)
                .background(Brush.horizontalGradient(stops), CircleShape)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape))
        },
        thumb = {
            Box(Modifier.size(24.dp).border(2.dp, Color.Black, CircleShape)
                .padding(2.dp).border(2.dp, Color.White, CircleShape))
        },
    )
}
