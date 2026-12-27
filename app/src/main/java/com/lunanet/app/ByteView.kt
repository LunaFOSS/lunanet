package com.lunanet.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.LastPage
import androidx.compose.material.icons.automirrored.outlined.NavigateBefore
import androidx.compose.material.icons.automirrored.outlined.NavigateNext
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun CapturePager(index: Int, count: Int, showEnds: Boolean = true, select: (Int) -> Unit) {
    if (count < 2) return
    val position = "Page ${index + 1} of $count"
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val buttons = if (showEnds) 192.dp else 96.dp
        val stack = maxWidth - buttons < (position.length * 8).dp * LocalDensity.current.fontScale
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (stack) Text(position, style = MaterialTheme.typography.labelLarge)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically) {
                if (showEnds) IconButton({ select(0) }, enabled = index > 0) {
                    Icon(Icons.AutoMirrored.Outlined.LastPage, "First page", Modifier.scale(-1f, 1f))
                }
                IconButton({ select(index - 1) }, enabled = index > 0) {
                    Icon(Icons.AutoMirrored.Outlined.NavigateBefore, "Previous page")
                }
                if (!stack) Text(position, style = MaterialTheme.typography.labelLarge)
                IconButton({ select(index + 1) }, enabled = index < count - 1) {
                    Icon(Icons.AutoMirrored.Outlined.NavigateNext, "Next page")
                }
                if (showEnds) IconButton({ select(count - 1) }, enabled = index < count - 1) {
                    Icon(Icons.AutoMirrored.Outlined.LastPage, "Last page")
                }
            }
        }
    }
}

// Keep only the most recently viewed page in each direction. Once a page
// is followed by another, the recorder can no longer append to it.
internal class BytePages(private val scope: CoroutineScope) {
    private class Page(val index: Int, val tail: CaptureParts?, val read: DetailRead<BytePage>)
    private val pages = mutableMapOf<String, Page>()

    @Composable
    fun Display(capture: CaptureParts, part: String, index: Int, total: Long, protocol: String,
        content: @Composable (BytePage) -> Unit) {
        val tail = capture.takeIf { index == it.count(part) - 1 }
        val current = pages[part]
        val page = remember(part, index, tail) {
            current?.takeIf { it.index == index && it.tail === tail } ?: Page(index, tail, DetailRead(scope) {
                withContext(Dispatchers.Default) {
                    capture.bytePage(part, index, protocol, partial = tail == null || capture.streamSize(part) < total)
                }
            })
        }
        if (page !== current) SideEffect {
            pages.put(part, page)?.read?.cancel()
        }
        page.read.Display(content)
    }
}

@Composable
internal fun rememberBytePages(): BytePages {
    val scope = rememberCoroutineScope()
    return remember { BytePages(scope) }
}

@Composable
internal fun ByteView(capture: CaptureParts, totalSent: Long, totalReceived: Long, protocol: String,
    pages: BytePages = rememberBytePages()) {
    val sent = capture.count("sent")
    val received = capture.count("received")
    if (sent == 0 && received == 0) {
        Caption("No bytes captured.")
        return
    }
    var incoming by rememberSaveable { mutableStateOf(sent == 0) }
    var sentPage by rememberSaveable { mutableIntStateOf(0) }
    var receivedPage by rememberSaveable { mutableIntStateOf(0) }
    val showReceived = sent == 0 || (incoming && received > 0)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(!showReceived, { incoming = false }, { Text("Sent") }, enabled = sent > 0)
        FilterChip(showReceived, { incoming = true }, { Text("Received") }, enabled = received > 0)
    }
    val part = if (showReceived) "received" else "sent"
    val count = if (showReceived) received else sent
    val index = (if (showReceived) receivedPage else sentPage).coerceIn(0, count - 1)
    CapturePager(index, count) { if (showReceived) receivedPage = it else sentPage = it }
    key(part, index) {
        val total = if (showReceived) totalReceived else totalSent
        val saved = capture.streamSize(part)
        val start = index.toLong() * STREAM_CHUNK_BYTES
        pages.Display(capture, part, index, total, protocol) { current ->
            val preview = current.preview
            val size = current.bytes.size
            if (count > 1) Caption("Bytes %,d–%,d of %,d".format(start + 1, start + size, saved))
            val amount = when {
                saved < total -> "First $saved of $total bytes"
                count > 1 -> ""
                size == 1 -> "1 byte"
                else -> "$size bytes"
            }
            Caption(joinFields(amount, preview.title, preview.note))
            preview.startLine?.let { ByteText(it) }
            preview.headers?.let { Disclosure("Headers") { ByteText(it) } }
            preview.text?.let {
                if (preview.startLine != null) Text("Body preview", style = MaterialTheme.typography.titleSmall)
                ByteText(it)
            }
            Disclosure("Raw bytes (hex)", initiallyOpen = preview.text == null && preview.startLine == null) {
                HexBytes(current.bytes, base = start)
            }
        }
    }
}

@Composable
internal fun byteStyle() = MaterialTheme.typography.bodySmall.copy(
    fontFamily = FontFamily.Monospace, textDirection = TextDirection.Ltr,
)

@Composable
internal fun ByteText(text: String) {
    val blocks = remember(text) { byteTextBlocks(text) }
    SelectionContainer {
        CaptureList {
            items(blocks.size) { index ->
                val block = blocks[index]
                val display = if (index == blocks.lastIndex) block else block.removeSuffix("\n").removeSuffix("\r")
                Text(display, style = byteStyle())
            }
        }
    }
}

// Bound the layout cost of both single-line documents and many tiny lines.
internal fun byteTextBlocks(text: String): List<String> = buildList {
    var start = 0
    var cursor = 0
    var lines = 0
    while (cursor < text.length) {
        val c = text[cursor++]
        if (c == '\r' && text.getOrNull(cursor) == '\n') cursor++
        if (c == '\r' || c == '\n') lines++
        if (lines == 24 || cursor - start >= 1024) {
            if (c.isHighSurrogate() && text.getOrNull(cursor)?.isLowSurrogate() == true) cursor++
            add(text.substring(start, cursor))
            start = cursor
            lines = 0
        }
    }
    if (start < text.length) add(text.substring(start))
}
