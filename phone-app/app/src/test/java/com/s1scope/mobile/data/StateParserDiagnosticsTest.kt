package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StateParserDiagnosticsTest {

    @Test
    fun `reports present field count and unknown keys`() {
        val result = StateParser.parseDetailed(
            """{"connected": true, "speed_kmh": 5.0, "brand_new_field": 1}""",
        )

        assertTrue(result.state.connected)
        assertEquals(5.0, result.state.speedKmh!!, 0.0)
        assertEquals(3, result.presentFieldCount)
        assertEquals(listOf("brand_new_field"), result.unknownKeys)
    }

    @Test
    fun `null fields are not counted as present`() {
        val result = StateParser.parseDetailed(
            """{"connected": true, "speed_kmh": null, "odometer_km": 10.0}""",
        )

        assertEquals(2, result.presentFieldCount)
        assertTrue(result.unknownKeys.isEmpty())
    }

    @Test
    fun `plain parse still returns the state`() {
        val state = StateParser.parse("""{"connected": true, "battery_percent": 64}""")
        assertEquals(64.0, state.batteryPercent!!, 0.0)
    }
}
