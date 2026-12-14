package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OdometerFilterTest {

    @Test
    fun `alternating precision readings settle on one value`() {
        val filter = OdometerFilter()
        val outputs = listOf(
            15_646.944, 15_646.0, 15_646.944, 15_646.0, 15_646.944,
        ).map(filter::filter)

        assertEquals(15_646.944, outputs.first()!!, 0.0)
        assertEquals(listOf(15_646.944), outputs.distinct())
    }

    @Test
    fun `the coarse reading never pulls the value back`() {
        val filter = OdometerFilter()

        assertEquals(15_646.0, filter.filter(15_646.0)!!, 0.0)
        assertEquals(15_646.0, filter.filter(15_646.0)!!, 0.0)
        assertEquals(15_647.0, filter.filter(15_647.0)!!, 0.0)
        assertEquals(15_647.0, filter.filter(15_646.0)!!, 0.0)
    }

    @Test
    fun `forward movement passes through immediately`() {
        val filter = OdometerFilter()
        filter.filter(10.0)

        assertEquals(10.01, filter.filter(10.01)!!, 1e-9)
        assertEquals(10.02, filter.filter(10.02)!!, 1e-9)
    }

    @Test
    fun `a real reset is followed`() {
        val filter = OdometerFilter()
        filter.filter(15_646.944)

        assertEquals(0.0, filter.filter(0.0)!!, 0.0)
        assertEquals(0.1, filter.filter(0.1)!!, 0.0)
    }

    @Test
    fun `missing readings stay missing`() {
        val filter = OdometerFilter()

        assertNull(filter.filter(null))
        assertEquals(10.0, filter.filter(10.0)!!, 0.0)
        assertNull(filter.filter(null))
        assertEquals(10.0, filter.filter(10.0)!!, 0.0)
    }
}
