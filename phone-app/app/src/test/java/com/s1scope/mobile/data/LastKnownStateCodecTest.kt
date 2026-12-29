package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LastKnownStateCodecTest {

    private val state = ScooterState(
        connected = true,
        telemetryStatus = "vehicle_asleep",
        batteryPercent = 64.5,
        packVoltage = 58.2,
        rangeKm = 72.0,
        odometerKm = 12345.6,
        speedKmh = 0.0,
        charging = false,
        locked = true,
        packTemperatureC = 27.5,
        cellVoltageDeltaMv = 42.0,
        latitude = 16.991393,
        longitude = 73.308865,
        locationAccuracyM = 8.0,
        locationProvider = "gps",
        faults = listOf("Battery_Temp_Warn"),
        framesPerSecond = 17,
    )

    @Test
    fun `snapshot round-trips the display fields through the state parser`() {
        val encoded = LastKnownStateCodec.encode(state, 1_700_000_000_000L)

        val snapshot = LastKnownStateCodec.decode(encoded)

        assertTrue(snapshot != null)
        assertEquals(1_700_000_000_000L, snapshot!!.savedAtMillis)
        val restored = snapshot.state
        assertEquals("vehicle_asleep", restored.telemetryStatus)
        assertEquals(64.5, restored.batteryPercent!!, 0.0)
        assertEquals(58.2, restored.packVoltage!!, 0.0)
        assertEquals(72.0, restored.rangeKm!!, 0.0)
        assertEquals(12345.6, restored.odometerKm!!, 0.0)
        assertEquals(false, restored.charging)
        assertEquals(true, restored.locked)
        assertEquals(27.5, restored.packTemperatureC!!, 0.0)
        assertEquals(42.0, restored.cellVoltageDeltaMv!!, 0.0)
        assertEquals(16.991393, restored.latitude!!, 1e-9)
        assertEquals(73.308865, restored.longitude!!, 1e-9)
        assertEquals(8.0, restored.locationAccuracyM!!, 0.0)
        assertEquals("gps", restored.locationProvider)
        assertEquals(listOf("Battery_Temp_Warn"), restored.faults)
        assertEquals(17, restored.framesPerSecond)
    }

    @Test
    fun `corrupt, wrong-version or timestamp-less snapshots are rejected`() {
        assertNull(LastKnownStateCodec.decode("not json"))
        assertNull(
            LastKnownStateCodec.decode(
                """{"version":99,"saved_at_ms":1700000000000,"state":{}}""",
            ),
        )
        assertNull(
            LastKnownStateCodec.decode(
                """{"version":1,"saved_at_ms":0,"state":{}}""",
            ),
        )
        assertNull(
            LastKnownStateCodec.decode(
                """{"version":1,"saved_at_ms":1700000000000}""",
            ),
        )
    }
}
