package com.lunanet.app

import kotlin.math.abs

internal data class TcpTiming(val attempt: Int, val elapsedUs: Long, val issue: String = "") {
    val connected get() = issue.isEmpty()
}

internal data class TcpTimingStats(
    val successes: Int,
    val minimumUs: Long,
    val medianUs: Double,
    val averageUs: Double,
    val p95Us: Long,
    val maximumUs: Long,
    val jitterUs: Double?,
)

internal fun tcpTimingStats(samples: List<TcpTiming>): TcpTimingStats? {
    val times = samples.filter { it.connected }.map { it.elapsedUs }.sorted()
    if (times.isEmpty()) return null

    // Don't bridge a timeout or missing sample when estimating jitter.
    val differences = samples.zipWithNext { a, b ->
        if (a.connected && b.connected && b.attempt == a.attempt + 1) abs(b.elapsedUs - a.elapsedUs) else null
    }.filterNotNull()
    val n = times.size
    val median = (times[(n - 1) / 2].toDouble() + times[n / 2]) / 2
    return TcpTimingStats(n, times.first(), median, times.average(), times[(95 * n - 1) / 100],
        times.last(), differences.takeIf { it.isNotEmpty() }?.average())
}
