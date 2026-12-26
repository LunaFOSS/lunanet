package com.lunanet.app

import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import kotlin.math.min
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal val HexScrollbarWidth = 16.dp

internal class ByteSelection {
    var range by mutableStateOf<IntRange?>(null)
    fun select(anchor: IntRange, hit: IntRange) {
        range = minOf(anchor.first, hit.first)..maxOf(anchor.last, hit.last)
    }
}

private fun LazyListState.hit(layout: HexLayout, cell: Float, point: Offset, initial: Boolean = false): IntRange? {
    val items = layoutInfo.visibleItemsInfo
    val target = items.lastOrNull { point.y >= it.offset } ?: items.firstOrNull() ?: return null
    val column = (point.x / cell).toInt()
    // A drag may extend past the grid. It must begin on a real byte or offset.
    if (initial) {
        if (point.y < target.offset || point.y >= target.offset + target.size) return null
        val count = layout.row(target.index).byteCount
        if (column >= layout.ascii + count || column in layout.hex + 3 * count until layout.ascii) return null
    }
    return layout.hit(target.index, column)
}

@Composable
internal fun HexGrid(
    bytes: ByteArray, base: Long, layout: HexLayout, style: TextStyle, cell: Float, scroll: LazyListState,
    selection: ByteSelection, modifier: Modifier,
) {
    val scope = rememberCoroutineScope()
    // Keep the first byte selected even when its row is recycled.
    suspend fun autoScroll(extend: (Offset) -> Unit, position: () -> Offset?) {
        while (true) {
            withFrameNanos { }
            val point = position() ?: break
            val height = scroll.layoutInfo.viewportSize.height
            val edge = min(height * .2f, cell * 5f)
            val delta = when {
                point.y < edge -> point.y - edge
                point.y > height - edge -> point.y - height + edge
                else -> 0f
            }
            if (delta != 0f && scroll.scrollBy(delta.coerceIn(-edge, edge) * .24f) != 0f) extend(point)
        }
    }
    val gestures = Modifier.pointerInput(layout, cell, scroll) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val first = scroll.hit(layout, cell, down.position, initial = true) ?: return@awaitEachGesture
            // Leave swipes in the offset column to the list or surrounding page.
            if (down.position.x < layout.hex * cell) {
                val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                up.consume()
                selection.range = first
                return@awaitEachGesture
            }
            val current = selection.range
            val handle = current != null && first.byteCount == 1 && (first.first == current.first || first.first == current.last)
            val anchor = when {
                handle && first.first == current!!.first -> current.last..current.last
                handle -> current!!.first..current.first
                else -> first
            }
            if (!handle) selection.range = first
            var drag: Offset? = null
            var job: Job? = null
            fun extend(position: Offset) {
                scroll.hit(layout, cell, position)?.let { selection.select(anchor, it) }
            }
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    change.consume()
                    if (!change.pressed) {
                        if (handle && drag == null) selection.range = null
                        break
                    }
                    if (drag == null && (change.position - down.position).getDistance() < viewConfiguration.touchSlop) continue
                    drag = change.position
                    extend(change.position)
                    if (job == null) job = scope.launch { autoScroll(::extend) { drag } }
                }
            } finally { job?.cancel() }
        }
    }
    val colors = MaterialTheme.colorScheme
    ScrollList(modifier.then(gestures), state = scroll, contentPadding = PaddingValues(end = HexScrollbarWidth)) {
        items(layout.rows) { index ->
            val row = layout.row(index)
            val line = remember(bytes, base, layout, index) { hexRow(bytes, row.first, base, layout.columns, layout.digits) }
            // Keep fully highlighted rows stable as either end moves.
            val mark = selection.range?.takeIf { it.last >= row.first && it.first <= row.last }?.let {
                maxOf(it.first, row.first - 1)..minOf(it.last, row.last + 1)
            }
            val text = remember(line, layout, index, mark, colors) {
                buildAnnotatedString {
                    append(line)
                    addStyle(SpanStyle(color = colors.primary), 0, layout.digits)
                    addStyle(SpanStyle(color = colors.onSurfaceVariant), layout.ascii, length)
                    if (mark != null) {
                        val from = maxOf(mark.first - row.first, 0)
                        val until = minOf(mark.last, row.last) - row.first + 1
                        val selected = SpanStyle(background = colors.primaryContainer, color = colors.onPrimaryContainer)
                        addStyle(selected, layout.hex + from * 3, layout.hex + until * 3 - 1)
                        addStyle(selected, layout.ascii + from, layout.ascii + until)
                        for (end in listOf(mark.first, mark.last)) if (end in row) {
                            val x = layout.hex + (end - row.first) * 3
                            addStyle(SpanStyle(textDecoration = TextDecoration.Underline), x, x + 2)
                        }
                    }
                }
            }
            Text(text, Modifier.fillMaxWidth().semantics {
                onClick(label = "Select row") { selection.range = row; true }
            }, softWrap = false, style = style, maxLines = 1)
        }
    }
}
