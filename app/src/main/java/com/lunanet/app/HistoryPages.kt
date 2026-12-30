package com.lunanet.app

// The history writer owns the index. Readers can keep an older list during
// a report, a cleanup preview or a poll. Copy only pages changed since publication.
internal class HistoryPages {
    private class Page {
        var rows = arrayOfNulls<HistoryEntry>(PAGE_SIZE)
        var shared = false

        fun write(offset: Int, row: HistoryEntry?) {
            if (shared) {
                rows = rows.copyOf()
                shared = false
            }
            rows[offset] = row
        }
    }

    private val positions = HashMap<String, Int>()
    private val pages = ArrayDeque<Page>()
    // Store positions relative to a moving page origin. Evicting the oldest
    // page then leaves the index for every surviving event intact.
    private var origin = 0
    private var start = 0
    private var end = 0
    private var nextCapture = 0
    private var published: List<HistoryEntry>? = null

    val size get() = positions.size
    operator fun contains(id: String) = id in positions
    operator fun get(id: String) = positions[id]?.let { at(it - origin) }
    fun firstOrNull() = if (size == 0) null else at(start)

    private fun at(index: Int) = pages[index / PAGE_SIZE].rows[index % PAGE_SIZE]

    fun put(row: HistoryEntry) {
        val prior = positions[row.id]
        if (prior == null) {
            positions[row.id] = origin + end
            if (end % PAGE_SIZE == 0) pages.addLast(Page())
            write(end++, row)
        } else write(prior - origin, row)
    }

    private fun write(index: Int, row: HistoryEntry?) {
        published = null
        pages[index / PAGE_SIZE].write(index % PAGE_SIZE, row)
        if (row != null && row.captureSize > 0 && index < nextCapture) nextCapture = index
    }

    fun firstCapture(): HistoryEntry? {
        while (nextCapture < end) {
            val row = at(nextCapture)
            if (row != null && row.captureSize > 0) return row
            nextCapture++
        }
        return null
    }

    fun remove(id: String): HistoryEntry? {
        val index = (positions.remove(id) ?: return null) - origin
        val row = checkNotNull(at(index))
        write(index, null)
        while (start < end && at(start) == null) start++
        while (start >= PAGE_SIZE) {
            pages.removeFirst()
            start -= PAGE_SIZE
            end -= PAGE_SIZE
            origin += PAGE_SIZE
            nextCapture = (nextCapture - PAGE_SIZE).coerceAtLeast(0)
        }
        return row
    }

    fun clear() {
        positions.clear()
        pages.clear()
        origin = 0
        start = 0
        end = 0
        nextCapture = 0
        published = null
    }

    // Arbitrary deletions can leave holes. Close them once per batch. The
    // common case of expiring a prefix needs no compaction.
    private fun compact() {
        var target = start
        for (source in start until end) {
            val row = at(source) ?: continue
            if (source != target) {
                write(target, row)
                positions[row.id] = origin + target
            }
            target++
        }
        val needed = (target + PAGE_SIZE - 1) / PAGE_SIZE
        while (pages.size > needed) pages.removeLast()
        for (index in target until minOf(end, pages.size * PAGE_SIZE)) write(index, null)
        end = target
    }

    fun snapshot(): List<HistoryEntry> {
        published?.let { return it }
        if (end - start != size) compact()
        val blocks = Array(pages.size) { index ->
            val page = pages[index]
            page.shared = true
            page.rows
        }
        return Snapshot(blocks, start, size).also { published = it }
    }

    private class Snapshot(
        val blocks: Array<Array<HistoryEntry?>>, val start: Int, override val size: Int,
    ) : AbstractList<HistoryEntry>(), RandomAccess {
        override fun get(index: Int): HistoryEntry {
            if (index < 0 || index >= size) throw IndexOutOfBoundsException()
            val position = start + index
            return checkNotNull(blocks[position / PAGE_SIZE][position % PAGE_SIZE])
        }
    }

    private companion object {
        const val PAGE_SIZE = 256
    }
}
