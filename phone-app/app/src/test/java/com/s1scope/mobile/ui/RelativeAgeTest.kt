package com.s1scope.mobile.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class RelativeAgeTest {
    private val now = 1_700_000_000_000L
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour

    @Test
    fun `ages read in coarse units`() {
        assertEquals("just now", formatRelativeAge(now, now))
        assertEquals("just now", formatRelativeAge(now, now - 30_000))
        assertEquals("just now", formatRelativeAge(now, now + 5_000))
        assertEquals("5m ago", formatRelativeAge(now, now - 5 * minute))
        assertEquals("3h ago", formatRelativeAge(now, now - 3 * hour))
        assertEquals("2d ago", formatRelativeAge(now, now - 2 * day))
    }
}
