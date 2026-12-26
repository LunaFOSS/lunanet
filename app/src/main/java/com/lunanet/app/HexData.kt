package com.lunanet.app

import java.util.Base64
import java.util.BitSet
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val HEX = "0123456789abcdef"
internal val IntRange.byteCount get() = last - first + 1

private fun StringBuilder.appendHex(byte: Byte) {
    val value = byte.toInt() and 255
    append(HEX[value shr 4]).append(HEX[value and 15])
}

internal fun hexRow(bytes: ByteArray, offset: Int, base: Long = 0, columns: Int = 8, digits: Int = 4): String = buildString {
    append((base + offset).toString(16).padStart(digits, '0')).append("  ")
    val end = minOf(offset + columns, bytes.size)
    for (i in offset until end) {
        appendHex(bytes[i])
        append(' ')
    }
    append("   ".repeat(offset + columns - end)).append(' ')
    for (i in offset until end) {
        val c = bytes[i].toInt().toChar()
        append(if (c in ' '..'~') c else '.')
    }
}

// Selection belongs to the bytes, independent of which rows are currently
// composed, the width of the screen, or which representation was touched.
internal class HexLayout(val columns: Int, val digits: Int, val size: Int) {
    val rows = (size + columns - 1) / columns
    val hex = digits + 2
    val ascii = hex + columns * 3 + 1

    fun row(index: Int) = index * columns until minOf(size, (index + 1) * columns)

    fun hit(index: Int, column: Int): IntRange {
        val row = row(index)
        if (column < hex) return row
        val byte = if (column >= ascii) column - ascii else (column - hex) / 3
        val offset = (row.first + byte).coerceAtMost(row.last)
        return offset..offset
    }
}

internal fun parseBytePosition(input: String, base: Long, size: Int): Int? {
    val text = input.trim()
    val value = if (text.startsWith("0x", ignoreCase = true)) text.drop(2).toLongOrNull(16) else text.toLongOrNull()
    if (value == null || value < base || value - base >= size) return null
    return (value - base).toInt()
}

internal fun bytePattern(query: String, hex: Boolean): ByteArray? {
    if (!hex) return query.encodeToByteArray().takeIf { it.isNotEmpty() }
    val digits = query.filterNot { it.isWhitespace() }
    if (digits.isEmpty() || digits.length % 2 != 0) return null
    return ByteArray(digits.length / 2) { index ->
        val high = digits[index * 2].digitToIntOrNull(16) ?: return null
        val low = digits[index * 2 + 1].digitToIntOrNull(16) ?: return null
        ((high shl 4) or low).toByte()
    }
}

// Even a page of identical bytes takes only one bit per possible match.
// Prefix lengths let overlapping matches share work on repetitive input.
internal class ByteMatches(private val starts: BitSet, private val length: Int) {
    val count = starts.cardinality()

    fun next(from: Int, forward: Boolean): IntRange? {
        if (count == 0) return null
        val position = if (forward) starts.nextSetBit(from + 1).takeIf { it >= 0 } ?: starts.nextSetBit(0)
            else starts.previousSetBit((from - 1).coerceAtLeast(-1)).takeIf { it >= 0 } ?: starts.length() - 1
        return position until position + length
    }
}

internal suspend fun ByteArray.findBytes(pattern: ByteArray): ByteMatches {
    require(pattern.isNotEmpty())
    val prefix = IntArray(pattern.size)
    fun advance(state: Int, byte: Byte): Int {
        var i = state
        while (i > 0 && byte != pattern[i]) i = prefix[i - 1]
        return if (pattern[i] == byte) i + 1 else i
    }
    for (i in 1 until pattern.size) prefix[i] = advance(prefix[i - 1], pattern[i])
    val matches = BitSet()
    var state = 0
    val context = currentCoroutineContext()
    for (i in indices) {
        if (i % 4096 == 0) context.ensureActive()
        state = advance(state, this[i])
        if (state == pattern.size) {
            matches.set(i + 1 - pattern.size)
            state = prefix[state - 1]
        }
    }
    return ByteMatches(matches, pattern.size)
}

internal enum class ByteFormat(val title: String) {
    HEX_BYTES("Hex"), TEXT("Text (UTF-8)"), BASE64("Base64"), ROWS("Formatted rows")
}

// Bound the size of a clipboard transaction before constructing its contents.
// The existing binary export remains available for an entire stream.
internal const val CLIP_CHARS = 200_000

internal fun ByteArray.copyAs(format: ByteFormat, selection: IntRange, base: Long, columns: Int): String? {
    require(!selection.isEmpty() && selection.first >= 0 && selection.last < size)
    val count = selection.byteCount
    if (count > CLIP_CHARS) return null
    return when (format) {
        ByteFormat.HEX_BYTES -> {
            if (count * 3 - 1 > CLIP_CHARS) return null
            buildString(count * 3) {
                for (i in selection) {
                    if (i != selection.first) append(' ')
                    appendHex(this@copyAs[i])
                }
            }
        }
        ByteFormat.TEXT -> try {
            decodeToString(selection.first, selection.last + 1, throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) { null }
        ByteFormat.BASE64 -> {
            if ((count + 2) / 3 * 4 > CLIP_CHARS) return null
            Base64.getEncoder().encodeToString(copyOfRange(selection.first, selection.last + 1))
        }
        ByteFormat.ROWS -> {
            val digits = (base + selection.last).toString(16).length.coerceAtLeast(4)
            if ((count + columns - 1) / columns * (digits + 4 * columns + 4) > CLIP_CHARS) return null
            val selected = copyOfRange(selection.first, selection.last + 1)
            (selected.indices step columns).joinToString("\n") { hexRow(selected, it, base + selection.first, columns, digits) }
        }
    }
}
