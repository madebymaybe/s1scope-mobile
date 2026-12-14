package com.s1scope.mobile.data.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class ContiguousWatermarkTest {

    @Test
    fun `empty input keeps the watermark`() {
        assertEquals(0, ContiguousWatermark.advance(0, emptyList()))
        assertEquals(4, ContiguousWatermark.advance(4, emptyList()))
    }

    @Test
    fun `contiguous run advances`() {
        assertEquals(3, ContiguousWatermark.advance(0, listOf(1, 2, 3)))
        assertEquals(5, ContiguousWatermark.advance(3, listOf(4, 5)))
    }

    @Test
    fun `a hole stops the walk`() {
        assertEquals(2, ContiguousWatermark.advance(0, listOf(1, 2, 4, 5)))
        assertEquals(0, ContiguousWatermark.advance(0, listOf(5, 6)))
    }

    @Test
    fun `duplicates and out of order input are harmless`() {
        assertEquals(3, ContiguousWatermark.advance(0, listOf(1, 2, 2, 1, 3, 3)))
        assertEquals(4, ContiguousWatermark.advance(2, listOf(4, 3, 4, 3)))
    }

    @Test
    fun `sequences at or below the watermark never move it backwards`() {
        assertEquals(9, ContiguousWatermark.advance(9, listOf(1, 9)))
    }

    @Test
    fun `walker streams the same result with constant state`() {
        val walker = ContiguousWatermark.Walker(2)
        assertEquals(true, walker.offer(3))
        assertEquals(true, walker.offer(3)) // duplicate
        assertEquals(false, walker.offer(5)) // hole at 4
        assertEquals(true, walker.offer(4)) // the hole can still be filled
        assertEquals(4, walker.watermark)
    }
}
