package com.lunanet.app

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class HexTool { OFFSET, COPY, EXPAND }

@Composable
internal fun HexBytes(bytes: ByteArray, base: Long = 0, fields: List<PacketField> = emptyList(),
    initialRange: IntRange? = null) {
    if (bytes.isEmpty()) return
    val selection = retain(base, initialRange) {
        ByteSelection().apply { range = initialRange?.takeIf { !it.isEmpty() && it.first >= 0 && it.last < bytes.size } }
    }
    val height = LocalWindowInfo.current.containerDpSize.height
    val minimum = if (fields.isEmpty()) 120.dp else 200.dp
    HexViewer(bytes, base, selection, Modifier.fillMaxWidth().heightIn(max = (height * .6f).coerceAtLeast(minimum)),
        fields, initial = selection.range?.first ?: 0)
}

@Composable
private fun HexViewer(bytes: ByteArray, base: Long, selection: ByteSelection, modifier: Modifier,
    fields: List<PacketField>, initial: Int = 0, expanded: Boolean = false) {
    val measurer = rememberTextMeasurer()
    val compact = byteStyle().copy(letterSpacing = 0.sp, lineHeight = 20.sp)
    val digits = (base + bytes.lastIndex).toString(16).length.coerceAtLeast(4)
    var tool by rememberMenuState<HexTool?>(null)
    var finding by rememberMenuState(false)
    var expandedAt by retain { mutableIntStateOf(0) }
    val request = remember { BringIntoViewRequester() }
    BoxWithConstraints(modifier.bringIntoViewRequester(request)) {
        val width = constraints.maxWidth - with(LocalDensity.current) { HexScrollbarWidth.roundToPx() }
        val (layout, style, cell) = remember(measurer, compact, width, digits, bytes.size, expanded) {
            fun measure(style: TextStyle) = measurer.measure("0".repeat(64), style).size.width / 64f
            fun enlarged(size: Int) = compact.copy(fontSize = size.sp, lineHeight = (size + 10).sp)
            // Each byte takes three hex cells (including the space) and one text cell.
            // Only the expanded grid reserves spare width for larger touch targets.
            val minimum = measure(if (expanded) enlarged(16) else compact)
            val capacity = maxOf(1, ((width / minimum).toInt() - digits - 3) / 4)
            val columns = if (expanded) Integer.highestOneBit(capacity).coerceAtMost(32) else capacity
            val grid = HexLayout(columns, digits, bytes.size)
            val style = if (expanded) (24 downTo 14 step 2).asSequence().map(::enlarged)
                .firstOrNull { measure(it) * (grid.ascii + columns) <= width } ?: compact else compact
            Triple(grid, style, measure(style))
        }
        val columns = layout.columns
        val scroll = rememberLazyListState(initial / columns)
        val scope = rememberCoroutineScope()
        fun reveal(range: IntRange) {
            selection.range = range
            val row = range.first / columns
            val visible = scroll.layoutInfo.visibleItemsInfo.firstOrNull { it.index == row }
            if (visible == null || visible.offset < 0 || visible.offset + visible.size > scroll.layoutInfo.viewportEndOffset) {
                val contextRows = minOf(2, scroll.layoutInfo.visibleItemsInfo.size / 3)
                scope.launch { scroll.scrollToItem((row - contextRows).coerceAtLeast(0)) }
            }
        }
        val mark = selection.range?.takeIf { it.last < bytes.size }
        // Rotation changes how many bytes fit in each row. Keep the selected
        // field in view without interfering with a drag in the current layout.
        LaunchedEffect(columns, selection) {
            if (mark != null) reveal(mark)
        }
        val range = mark ?: bytes.indices
        Column {
            if (fields.isNotEmpty() && !finding) PacketFieldPicker(fields, mark) {
                reveal(it)
                scope.launch { request.bringIntoView() }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically) {
                if (mark != null) CompactAction("Clear selection", Icons.Outlined.Close) { selection.range = null }
                CompactAction("Find on this page", Icons.Outlined.Search, toggled = finding) { finding = !finding }
                CompactAction("Go to offset or select range", Icons.Outlined.Numbers) { tool = HexTool.OFFSET }
                CompactAction(if (mark == null) "Copy bytes" else "Copy selection", Icons.Outlined.ContentCopy) {
                    tool = HexTool.COPY
                }
                if (!expanded) CompactAction("Expand bytes", Icons.Outlined.OpenInFull) {
                    expandedAt = mark?.first ?: scroll.firstVisibleItemIndex * columns
                    tool = HexTool.EXPAND
                }
            }
            if (finding) {
                BackHandler { finding = false }
                DialogBack { finding = false }
                FindBytes(bytes, ::reveal, selection)
            }
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                HexGrid(bytes, base, layout, style, cell, scroll, selection, Modifier.fillMaxWidth().weight(1f, fill = expanded))
            }
            Text(if (mark == null) "Drag to select · Scroll in the left column" else byteRangeLabel(mark, base),
                style = MaterialTheme.typography.labelMedium,
                color = if (mark == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp))
        }
        val close = { tool = null }
        when (tool) {
            null -> Unit
            HexTool.COPY -> CopyBytes(bytes, range, columns, base, close)
            HexTool.OFFSET -> OffsetSheet(bytes.size, base, close, ::reveal)
            HexTool.EXPAND -> SheetFrame("Raw bytes", {
                selection.range?.let { reveal(it) }
                close()
            }, maxWidth = Dp.Infinity) {
                HexViewer(bytes, base, selection, Modifier.fillMaxSize().padding(start = 12.dp, end = 4.dp),
                    fields, expandedAt, expanded = true)
            }
        }
    }
}

internal fun byteRangeLabel(range: IntRange, base: Long): String {
    val start = "0x" + (base + range.first).toString(16)
    return if (range.byteCount == 1) "$start · 1 byte"
    else "$start–0x${(base + range.last).toString(16)} · ${range.byteCount} bytes"
}

@Composable
private fun OffsetSheet(size: Int, base: Long, close: () -> Unit, reveal: (IntRange) -> Unit) {
    var start by retain { mutableStateOf("") }
    var end by retain { mutableStateOf("") }
    val from = parseBytePosition(start, base, size)
    val last = if (end.isBlank()) from else parseBytePosition(end, base, size)
    val valid = from != null && last != null && last >= from
    Sheet("Select bytes", close) {
        Caption(byteRangeLabel(0 until size, base))
        Field("First offset", start, placeholder = "e.g. 32 or 0x20") { start = it }
        Field("Last offset (optional)", end) { end = it }
        if (start.isNotEmpty() && !valid) RuleWarning("Enter offsets within this range, in ascending order.")
        MainButton(if (end.isBlank()) "Go to byte" else "Select range", enabled = valid) {
            reveal(requireNotNull(from)..requireNotNull(last))
            close()
        }
        TextButton(onClick = { reveal(0 until size); close() }) { Text("Select all") }
    }
}

@Composable
private fun FindBytes(bytes: ByteArray, reveal: (IntRange) -> Unit, selection: ByteSelection) {
    var query by retain { mutableStateOf("") }
    var hex by retain { mutableStateOf(false) }
    val pattern = remember(query, hex) { bytePattern(query, hex) }
    var matches by remember { mutableStateOf<ByteMatches?>(null) }
    LaunchedEffect(bytes, pattern) {
        matches = null
        val previous = selection.range
        if (query.isNotEmpty()) selection.range = null
        if (pattern == null) return@LaunchedEffect
        val results = withContext(Dispatchers.Default) { bytes.findBytes(pattern) }
        matches = results
        if (previous != null && results.next(previous.first - 1, true) == previous) selection.range = previous
        else results.next(-1, true)?.let(reveal)
    }
    val result = matches
    fun step(next: Boolean) {
        result?.next(selection.range?.first ?: -1, next)?.let(reveal)
    }
    Field(if (hex) "Hex on this page" else "Text on this page", query, placeholder = if (hex) "e.g. 17 03 03" else "UTF-8",
        trailingIcon = {
            TextButton(onClick = { hex = !hex }) { Text(if (hex) "Text" else "Hex") }
        }) { query = it.take(4096) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(when {
            query.isEmpty() -> ""
            pattern == null -> "Use hex pairs"
            result == null -> "Searching…"
            result.count == 0 -> "No matches"
            result.count == 1 -> "1 match"
            else -> "${result.count} matches"
        }, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        CompactAction("Previous match", Icons.Outlined.KeyboardArrowUp, enabled = result != null && result.count > 0) { step(false) }
        CompactAction("Next match", Icons.Outlined.KeyboardArrowDown, enabled = result != null && result.count > 0) { step(true) }
    }
}

@Composable
private fun CopyBytes(bytes: ByteArray, range: IntRange, columns: Int, base: Long, close: () -> Unit) {
    val context = LocalContext.current
    var error by remember { mutableStateOf("") }
    var copying by remember { mutableStateOf<ByteFormat?>(null) }
    LaunchedEffect(copying) {
        val format = copying ?: return@LaunchedEffect
        val text = withContext(Dispatchers.Default) { bytes.copyAs(format, range, base, columns) }
        if (text == null) {
            error = if (format == ByteFormat.TEXT && range.byteCount <= CLIP_CHARS) "These bytes aren’t valid UTF-8."
                else "Too large for the clipboard. Select fewer bytes."
            copying = null
            return@LaunchedEffect
        }
        val clip = ClipData.newPlainText("Captured bytes", text)
        try {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
            close()
        } catch (_: RuntimeException) {
            error = "Couldn’t copy these bytes."
            copying = null
        }
    }
    Sheet("Copy bytes", close) {
        Caption(byteRangeLabel(range, base))
        Panel {
            for (format in ByteFormat.entries) Line(format.title, icon = Icons.Outlined.ContentCopy,
                onClick = { if (copying == null) copying = format })
        }
        if (error.isNotBlank()) RuleWarning(error)
        if (copying != null) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}
