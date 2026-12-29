package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test

internal class TcpTimingTest {
    @Test fun timeoutSeparatesConsecutiveSuccessesAndDoesNotSkewTimings() {
        val stats = requireNotNull(tcpTimingStats(listOf(
            TcpTiming(1, 12_000), TcpTiming(2, 8_000),
            TcpTiming(3, 5_000_000, "Timed out"),
            TcpTiming(4, 40_000), TcpTiming(5, 50_000),
        )))
        assertEquals(4, stats.successes)
        assertEquals(8_000L, stats.minimumUs)
        assertEquals(50_000L, stats.maximumUs)
        assertEquals(26_000.0, stats.medianUs, 0.0)
        assertEquals(27_500.0, stats.averageUs, 0.0)
        assertEquals(7_000.0, requireNotNull(stats.jitterUs), 0.0)
    }

    @Test fun percentileExcludesOneOutlierInTwentySuccesses() {
        val samples = (1..19).map { TcpTiming(it, 1_000) } + TcpTiming(20, 140_000)
        val stats = requireNotNull(tcpTimingStats(samples))
        assertEquals(1_000L, stats.p95Us)
        assertEquals(140_000L, stats.maximumUs)
        assertEquals(140_000L, requireNotNull(tcpTimingStats(samples.drop(1))).p95Us)
    }

    @Test fun unavailableDataDoesNotLookLikeZeroLatencyOrJitter() {
        val refused = TcpTiming(2, 50, "Connection refused")
        assertNull(tcpTimingStats(listOf(refused)))
        val isolated = listOf(TcpTiming(1, 400), refused, TcpTiming(3, 401))
        val stats = requireNotNull(tcpTimingStats(isolated))
        assertNull(stats.jitterUs)
        assertEquals(400.5, stats.medianUs, 0.0)
        assertEquals(0.0, requireNotNull(tcpTimingStats(listOf(TcpTiming(1, 400), TcpTiming(2, 400)))?.jitterUs), 0.0)
    }
}
