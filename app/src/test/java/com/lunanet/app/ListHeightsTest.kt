package com.lunanet.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ListHeightsTest {
    @Test fun headerHeightDoesNotChangeAsTheMapScrollsAway() {
        val heights = ListHeights(3)
        listOf(0, 92, 312, 56, 56, 56).forEachIndexed(heights::measure)
        val total = 92 + 312 + 50 * 56
        assertEquals(total, heights.content(53))
        for (index in 7..52) heights.measure(index, if (index % 7 == 0) 72 else 56)
        assertEquals(total, heights.content(53))
        assertEquals(2 to 60, heights.target(152))
        assertEquals(152, heights.position(2, 60, 312))
        assertEquals(heights.start(7) + 28, heights.position(7, 36, 72))
        assertEquals(heights.start(8), heights.position(7, 72, 72))
        for (index in 3..52) {
            assertEquals(index to 10, heights.target(heights.start(index) + 10))
        }
        heights.measure(1, 162)
        assertEquals(total + 70, heights.content(53))
    }
}
