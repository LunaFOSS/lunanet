package com.lunanet.app

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

// As in Luna Explorer, keep a visible thumb while content overflows. Read the
// position at draw time so scrolling doesn't recompose the surrounding page.
private class Thumb(val start: Float, val length: Float, val travel: Float)

// A tall header such as the map must not become the estimated size of every
// result. Keep its actual height even offscreen. Use the same coordinates for
// drawing and dragging, including the scrollable portion of each header.
internal class ListHeights(headerCount: Int) {
    private val headers = IntArray(headerCount)
    private var measuredRow = 0
    private var estimatedRow = 1
    private val row get() = if (measuredRow > 0) measuredRow else estimatedRow
    private var width = 0
    private var padding = 0

    fun measure(index: Int, size: Int) {
        if (index in headers.indices) headers[index] = size
        else if (measuredRow == 0 && size > 0) measuredRow = size
    }

    fun update(state: LazyListState, estimatedRow: Int) {
        val info = state.layoutInfo
        if (width != info.viewportSize.width) {
            width = info.viewportSize.width
            measuredRow = 0
            headers.fill(0)
        }
        padding = info.beforeContentPadding + info.afterContentPadding
        this.estimatedRow = estimatedRow.coerceAtLeast(1)
        for (item in info.visibleItemsInfo) measure(item.index, item.size)
    }

    fun start(index: Int): Int {
        var total = 0
        for (i in 0 until minOf(headers.size, index)) total += headers[i]
        return total + (index - headers.size).coerceAtLeast(0) * row
    }

    fun content(count: Int) = start(count) + padding

    // A wrapped country name can make a row taller. Advance by that row’s
    // fraction so the thumb never jumps backwards at the next row.
    fun position(index: Int, offset: Int, size: Int): Int = start(index) +
        if (index < headers.size || size <= 0 || size == row) offset
        else (offset.toFloat() * row / size).roundToInt()

    fun target(offset: Int): Pair<Int, Int> {
        var remaining = offset
        for ((index, height) in headers.withIndex()) {
            if (remaining < height) return index to remaining
            remaining -= height
        }
        return headers.size + remaining / row to remaining % row
    }
}

private fun ScrollableState.thumb(track: Float, density: Density, heights: ListHeights?): Thumb? {
    if (track <= 0 || (!canScrollForward && !canScrollBackward)) return null
    val minimum = with(density) { 48.dp.toPx() }
    val metrics = scrollIndicatorState ?: return null
    val list = this as? LazyListState
    val viewport = metrics.viewportSize.toFloat()
    val content = if (list != null && heights != null) {
        heights.update(list, with(density) { 56.dp.roundToPx() })
        heights.content(list.layoutInfo.totalItemsCount).toFloat()
    } else metrics.contentSize.toFloat()
    if (viewport <= 0 || content <= 0) return null
    // Lazy lists estimate content size from the visible rows. Anchor both
    // ends even when the rows differ in height.
    val fraction = when {
        !canScrollBackward -> 0f
        !canScrollForward -> 1f
        list != null && heights != null -> {
            val index = list.firstVisibleItemIndex
            val size = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size ?: 0
            val offset = heights.position(index, list.firstVisibleItemScrollOffset, size)
            (offset / (content - viewport).coerceAtLeast(1f)).coerceIn(0f, 1f)
        }
        else -> (metrics.scrollOffset / (content - viewport).coerceAtLeast(1f)).coerceIn(0f, 1f)
    }
    val length = (track * viewport / content).coerceIn(minimum.coerceAtMost(track * .6f), track * .94f)
    return Thumb(fraction * (track - length), length, track - length)
}

internal fun Modifier.scrollbar(
    state: ScrollableState, horizontal: Boolean = false, heights: ListHeights? = null,
): Modifier = composed {
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var dragging by remember { mutableStateOf(false) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val color = MaterialTheme.colorScheme.primary.copy(alpha = if (dragging) 1f else .7f)
    val rail = MaterialTheme.colorScheme.onSurface.copy(alpha = .10f)
    fun jump(fraction: Float) {
        when (state) {
            is ScrollState -> {
                job?.cancel()
                job = scope.launch { state.scrollTo((fraction * state.maxValue).roundToInt()) }
            }
            is LazyListState -> {
                val count = state.layoutInfo.totalItemsCount
                val metrics = state.scrollIndicatorState ?: return
                val content = heights?.content(count) ?: metrics.contentSize
                if (count == 0 || content <= 0) return
                val average = content.toFloat() / count
                val offset = fraction * (content - metrics.viewportSize).coerceAtLeast(0)
                if (fraction >= 1f) state.requestScrollToItem(count - 1)
                else if (heights != null) {
                    val (row, delta) = heights.target(offset.roundToInt())
                    state.requestScrollToItem(row.coerceAtMost(count - 1), delta)
                }
                else {
                    val row = (offset / average).toInt().coerceIn(0, count - 1)
                    state.requestScrollToItem(row, (offset - row * average).roundToInt())
                }
            }
        }
    }
    drawWithContent {
        drawContent()
        val track = if (horizontal) size.width else size.height
        val thumb = state.thumb(track, this, heights) ?: return@drawWithContent
        val width = (if (dragging) 8.dp else 5.dp).toPx()
        val inset = 3.dp.toPx()
        val edge = if (horizontal) size.height - width - inset else if (rtl) inset else size.width - width - inset
        val start = if (horizontal && rtl) thumb.travel - thumb.start else thumb.start
        val radius = CornerRadius(width / 2)
        drawRoundRect(rail, if (horizontal) Offset(0f, edge) else Offset(edge, 0f),
            if (horizontal) Size(track, width) else Size(width, track), radius)
        drawRoundRect(color, if (horizontal) Offset(start, edge) else Offset(edge, start),
            if (horizontal) Size(thumb.length, width) else Size(width, thumb.length), radius)
    }.pointerInput(state, horizontal, rtl, heights) {
        awaitEachGesture {
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            val track = (if (horizontal) size.width else size.height).toFloat()
            val thumb = state.thumb(track, this, heights) ?: return@awaitEachGesture
            val edge = when {
                horizontal -> size.height - down.position.y
                rtl -> down.position.x
                else -> size.width - down.position.x
            }
            val start = if (horizontal && rtl) thumb.travel - thumb.start else thumb.start
            val grab = (if (horizontal) down.position.x else down.position.y) - start
            if (edge > (if (horizontal) 10.dp else 16.dp).toPx() || grab !in 0f..thumb.length) return@awaitEachGesture
            down.consume()
            dragging = true
            try {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                    change.consume()
                    if (!change.pressed) break
                    val position = if (horizontal) change.position.x else change.position.y
                    val fraction = ((position - grab) / thumb.travel).coerceIn(0f, 1f)
                    jump(if (horizontal && rtl) 1f - fraction else fraction)
                }
            } finally { dragging = false }
        }
    }
}

// After the inner viewport has scrolled, keep excess motion at its edges.
// If all its content fits, leave the whole gesture to the surrounding page.
internal fun Modifier.keepScrollInside(state: ScrollableState): Modifier = composed {
    val boundary = remember(state) {
        object : NestedScrollConnection {
            private val overflows get() = state.canScrollForward || state.canScrollBackward

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) =
                if (overflows) Offset(0f, available.y) else Offset.Zero

            override suspend fun onPostFling(consumed: Velocity, available: Velocity) =
                if (overflows) Velocity(0f, available.y) else Velocity.Zero
        }
    }
    nestedScroll(boundary)
}

@Composable
internal fun ScrollList(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    heights: ListHeights? = null,
    content: LazyListScope.() -> Unit,
) {
    LazyColumn(modifier.keepScrollInside(state).scrollbar(state, heights = heights), state = state, contentPadding = contentPadding,
        verticalArrangement = verticalArrangement, content = content)
}

@Composable
internal fun ColumnScope.SheetList(
    state: LazyListState = rememberLazyListState(),
    content: LazyListScope.() -> Unit,
) {
    ScrollList(Modifier.fillMaxWidth().weight(1f), state,
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, bottom = 12.dp), content = content)
}

@Composable
internal fun CaptureList(content: LazyListScope.() -> Unit) {
    val height = LocalWindowInfo.current.containerDpSize.height
    ScrollList(Modifier.fillMaxWidth().heightIn(max = (height * .65f).coerceAtLeast(120.dp)),
        contentPadding = PaddingValues(end = 12.dp), content = content)
}
