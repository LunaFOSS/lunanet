package com.lunanet.app

import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DragHandle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import org.json.JSONArray

internal fun Doc.moveRule(expected: List<Doc>, from: Int, to: Int): Doc {
    val rules = rows("rules").toMutableList()
    if (rules != expected || from !in rules.indices || to !in rules.indices)
        throw InvalidSettings("Rules changed. Choose the position again.")
    rules.add(to, rules.removeAt(from))
    return change("rules" to JSONArray(rules))
}

@Composable
internal fun SetPriority(
    app: NetApplication, cfg: Doc, profile: Doc, rules: List<Doc>, from: Int, close: () -> Unit,
    moved: (Int) -> Unit = {},
) {
    var input by remember { mutableStateOf("") }
    val position = input.toIntOrNull() ?: 0
    Sheet("Set priority", close) {
        RuleLine(cfg, profile, rules[from], from + 1, null, compact = true)
        Caption("Position 1 runs first across all folders.")
        OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("Position (1–${rules.size})") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AssistChip({ input = "1" }, label = { Text("First") })
            AssistChip({ input = rules.size.toString() }, label = { Text("Last") })
        }
        val to = position - 1
        SavePolicy(app, profile, { close(); moved(to) }, to in rules.indices && to != from, "Move rule", previewRulesIn = cfg) {
            it.moveRule(rules, from, to)
        }
    }
}

// Only the preview moves while the pointer is down. Each row keeps its key and gesture
// detector as it changes position, including while the list scrolls beneath the handle.
private class PriorityDrag(val rules: List<Doc>, val list: LazyListState) {
    var preview by mutableStateOf(rules)
        private set
    var active by mutableStateOf<Doc?>(null)
        private set
    var center by mutableFloatStateOf(0f)
        private set
    var saving by mutableStateOf(false)
        private set

    fun start(rule: Doc) {
        if (saving || active != null) return
        val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == rule.id } ?: return
        center = row.offset + row.size / 2f
        active = rule
    }

    fun move(delta: Float) {
        val rule = active ?: return
        center += delta
        val rows = list.layoutInfo.visibleItemsInfo
        val row = rows.firstOrNull { it.key == rule.id } ?: return
        val top = center - row.size / 2f
        val bottom = top + row.size
        val target = rows.firstOrNull { it.index < row.index && it.offset + it.size / 2f > top }
            ?: rows.lastOrNull { it.index > row.index && it.offset + it.size / 2f < bottom } ?: row
        // Several pointer events can arrive between layouts. Remove the dragged rule
        // by identity, even when the preview has already moved it past the measured row.
        if (preview[target.index] === rule) return
        // Keep the viewport in place when its first key moves.
        if (minOf(row.index, target.index) == list.firstVisibleItemIndex)
            list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        preview = preview.toMutableList().apply { remove(rule); add(target.index, rule) }
    }

    fun offset(rule: Doc): Float {
        val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == rule.id } ?: return 0f
        return center - row.offset - row.size / 2f
    }

    fun cancel() {
        if (preview !== rules)
            list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        active = null
        preview = rules
        saving = false
    }

    fun drop(save: (Int, Int) -> Unit) {
        val rule = active ?: return
        active = null
        val from = rules.indexOf(rule)
        val to = preview.indexOf(rule)
        if (from == to) return
        saving = true
        save(from, to)
    }
}

@Composable
private fun AutoScroll(drag: PriorityDrag) {
    val density = LocalDensity.current
    LaunchedEffect(drag, drag.active, density) {
        if (drag.active == null) return@LaunchedEffect
        val speed = with(density) { 840.dp.toPx() }
        val band = with(density) { 64.dp.toPx() }
        var last = withFrameMillis { it }
        while (drag.active != null) {
            val now = withFrameMillis { it }
            val layout = drag.list.layoutInfo
            val edge = minOf(band, layout.viewportSize.height / 3f)
            if (edge <= 0f) break
            val distance = drag.center - drag.center.coerceIn(layout.viewportStartOffset + edge, layout.viewportEndOffset - edge)
            val step = (distance / edge).coerceIn(-1f, 1f) * speed * (now - last).coerceAtMost(24) / 1000f
            last = now
            if (step != 0f && drag.list.scrollBy(step) != 0f) drag.move(0f)
        }
    }
}

@Composable
internal fun RulePriority(app: NetApplication, cfg: Doc, profile: Doc, rules: List<Doc>, close: () -> Unit) {
    val list = rememberLazyListState()
    val drag = remember(rules) { PriorityDrag(rules, list) }
    var error by remember { mutableStateOf("") }
    var setting by remember(rules) { mutableStateOf<Int?>(null) }
    fun save(from: Int, to: Int) {
        error = ""
        app.save(onError = { error = it; drag.cancel() }) { current ->
            current.updateProfile(profile.id) { it.moveRule(rules, from, to) }
        }
    }
    SheetFrame("Rule priority", close, titleAction = {
        HelpButton("How priority works") {
            Caption("Rules run from top to bottom across folders. Every match applies. A block wins even after a route is chosen. " +
                "All matching speed limits apply. For routes, DNS, local answers and traffic priority, the first choice wins. " +
                "For local names, only DNS rules that target the name can choose a server.")
            Spacer(Modifier.height(8.dp))
            Caption("Under More options → Later rules, a rule can skip the rest, including blocks, when it matches or when a condition fails. " +
                "Only the selected apps and destinations are affected. Global protections always apply.")
        }
    }) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 6.dp)) {
            Caption("Drag a handle or tap it to set a position. The order applies across all folders.")
            if (error.isNotBlank()) RuleWarning(error)
        }
        AutoScroll(drag)
        SheetList(list) {
            itemsIndexed(drag.preview, key = { _, rule -> rule.id }) { index, rule ->
                val moving = drag.active === rule
                val modifier = if (moving) Modifier.zIndex(1f).graphicsLayer { translationY = drag.offset(rule) }
                    else Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null)
                Surface(modifier, color = if (moving) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.background,
                    shadowElevation = if (moving) 4.dp else 0.dp) {
                    Column {
                        RuleLine(cfg, profile, rule, index + 1, null, compact = true) {
                            Box(Modifier.pointerInput(drag, rule) {
                                detectVerticalDragGestures(
                                    onDragStart = { drag.start(rule) },
                                    onDragCancel = drag::cancel,
                                    onDragEnd = { drag.drop(::save) },
                                ) { _, delta -> drag.move(delta) }
                            }) {
                                CompactAction("Move rule ${index + 1}", Icons.Outlined.DragHandle, enabled = !drag.saving) {
                                    setting = index
                                }
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
        setting?.let { from ->
            SetPriority(app, cfg, profile, rules, from, { setting = null }) { to -> list.requestScrollToItem(to) }
        }
    }
}
