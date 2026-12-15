package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StateParserLocationTest {

    @Test
    fun `parses a full location payload`() {
        val state = StateParser.parse(
            """{
              "connected": true,
              "latitude": 51.5074,
              "longitude": -0.1278,
              "location_accuracy_m": 4.5,
              "location_altitude_m": 35.2,
              "location_speed_kmh": 12.3,
              "location_bearing_deg": 187.0,
              "location_fix_age_s": 3.0,
              "location_provider": "gps"
            }""",
        )

        assertEquals(51.5074, state.latitude!!, 0.000001)
        assertEquals(-0.1278, state.longitude!!, 0.000001)
        assertEquals(4.5, state.locationAccuracyM!!, 0.0001)
        assertEquals(35.2, state.locationAltitudeM!!, 0.0001)
        assertEquals(12.3, state.locationSpeedKmh!!, 0.0001)
        assertEquals(187.0, state.locationBearingDeg!!, 0.0001)
        assertEquals(3.0, state.locationFixAgeS!!, 0.0001)
        assertEquals("gps", state.locationProvider)
    }

    @Test
    fun `absent location fields stay null`() {
        val state = StateParser.parse("""{"connected": true}""")

        assertNull(state.latitude)
        assertNull(state.longitude)
        assertNull(state.locationAccuracyM)
        assertNull(state.locationAltitudeM)
        assertNull(state.locationSpeedKmh)
        assertNull(state.locationBearingDeg)
        assertNull(state.locationFixAgeS)
        assertNull(state.locationProvider)
    }

    @Test
    fun `null location fields stay null`() {
        val state = StateParser.parse(
            """{
              "connected": true,
              "latitude": null,
              "longitude": null,
              "location_accuracy_m": null,
              "location_altitude_m": null,
              "location_speed_kmh": null,
              "location_bearing_deg": null,
              "location_fix_age_s": null,
              "location_provider": null
            }""",
        )

        assertNull(state.latitude)
        assertNull(state.longitude)
        assertNull(state.locationAccuracyM)
        assertNull(state.locationAltitudeM)
        assertNull(state.locationSpeedKmh)
        assertNull(state.locationBearingDeg)
        assertNull(state.locationFixAgeS)
        assertNull(state.locationProvider)
    }

    @Test
    fun `malformed location values stay null instead of throwing`() {
        val state = StateParser.parse(
            """{
              "connected": true,
              "latitude": "garbage",
              "longitude": true,
              "location_accuracy_m": {"nested": 1},
              "location_altitude_m": [1, 2],
              "location_speed_kmh": "fast",
              "location_bearing_deg": {},
              "location_fix_age_s": [],
              "location_provider": ""
            }""",
        )

        assertNull(state.latitude)
        assertNull(state.longitude)
        assertNull(state.locationAccuracyM)
        assertNull(state.locationAltitudeM)
        assertNull(state.locationSpeedKmh)
        assertNull(state.locationBearingDeg)
        assertNull(state.locationFixAgeS)
        assertNull(state.locationProvider)
    }

    @Test
    fun `out of range coordinates are dropped but other fields survive`() {
        val state = StateParser.parse(
            """{"connected": true, "latitude": 999, "longitude": -999,
               "location_accuracy_m": 5, "location_provider": "network"}""",
        )

        assertNull(state.latitude)
        assertNull(state.longitude)
        assertEquals(5.0, state.locationAccuracyM!!, 0.0)
        assertEquals("network", state.locationProvider)
    }

    @Test
    fun `zero coordinates and zero values are preserved`() {
        val state = StateParser.parse(
            """{"connected": true, "latitude": 0, "longitude": 0,
               "location_accuracy_m": 0, "location_fix_age_s": 0}""",
        )

        assertEquals(0.0, state.latitude!!, 0.0)
        assertEquals(0.0, state.longitude!!, 0.0)
        assertEquals(0.0, state.locationAccuracyM!!, 0.0)
        assertEquals(0.0, state.locationFixAgeS!!, 0.0)
    }

    @Test
    fun `location keys are known keys not unknown keys`() {
        val result = StateParser.parseDetailed(
            """{
              "connected": true,
              "latitude": 51.5074,
              "longitude": -0.1278,
              "location_accuracy_m": 4.5,
              "location_altitude_m": 35.2,
              "location_speed_kmh": 12.3,
              "location_bearing_deg": 187.0,
              "location_fix_age_s": 3.0,
              "location_provider": "gps"
            }""",
        )

        assertTrue(result.unknownKeys.isEmpty())
        assertTrue(ScooterLocationUri.hasFix(result.state.latitude, result.state.longitude))
    }
}
