package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class StateParserTest {

    @Test
    fun `parses a full state payload`() {
        val state = StateParser.parse(FULL_STATE)

        assertTrue(state.connected)
        assertTrue(state.vehicleDataAvailable)
        assertEquals("active", state.telemetryStatus)
        assertEquals("registered", state.canRegistrationStatus)
        assertEquals("192.168.1.42", state.host)
        assertEquals("0.3.7", state.appVersion)
        assertEquals(9, state.buildNumber)

        assertEquals(82.5, state.batteryPercent!!, 0.0001)
        assertEquals("Display_SoC", state.batteryPercentSource)
        assertEquals(41.2, state.rangeKm!!, 0.0001)
        assertEquals(24.7, state.speedKmh!!, 0.0001)
        assertEquals(1234.5, state.odometerKm!!, 0.0001)
        assertEquals(57.8, state.packVoltage!!, 0.0001)

        assertEquals(false, state.charging)
        assertEquals(false, state.chargerPluggedIn)
        assertEquals(true, state.locked)
        assertEquals(true, state.sideStandUp)
        assertEquals("standby", state.vehicleState)
    }

    @Test
    fun `null fields stay null`() {
        val state = StateParser.parse(FULL_STATE)

        assertNull(state.batteryHealthPercent)
        assertNull(state.balancingTemperatureC)
        assertNull(state.chargingPowerW)
        assertNull(state.chargeTimeTo80SlowMin)
    }

    @Test
    fun `false booleans are not confused with missing values`() {
        val state = StateParser.parse("""{"connected": true, "charging": false, "locked": true}""")

        assertEquals(false, state.charging)
        assertEquals(true, state.locked)
        assertNull(state.sideStandUp)
    }

    @Test
    fun `missing optional fields use defaults`() {
        val state = StateParser.parse("""{"connected": false}""")

        assertFalse(state.connected)
        assertNull(state.appVersion)
        assertNull(state.speedKmh)
        assertEquals(emptyList<String>(), state.faults)
        assertEquals(emptyMap<String, Int>(), state.canFrameCounts60s)
        assertEquals(emptyMap<String, Long>(), state.socFrameCounts)
        assertEquals(emptyMap<String, Double>(), state.socLastValues)
    }

    @Test
    fun `parses faults and nested maps`() {
        val state = StateParser.parse(FULL_STATE)

        assertEquals(listOf("BMS_Overvoltage", "MCU_Overheat"), state.faults)
        assertEquals(120, state.canFrameCounts60s["0x352"])
        assertEquals(60, state.canFrameCounts60s["0x120"])
        assertEquals(120L, state.socFrameCounts["display_soc"])
        assertEquals(60L, state.socFrameCounts["overall_soc"])
        assertEquals(82.5, state.socLastValues["Display_SoC"]!!, 0.0001)
        assertEquals(83.0, state.socLastValues["Overall_SOC"]!!, 0.0001)
    }

    @Test
    fun `zero values are preserved`() {
        val state = StateParser.parse("""{"connected": true, "speed_kmh": 0, "battery_percent": 0}""")

        assertEquals(0.0, state.speedKmh!!, 0.0)
        assertEquals(0.0, state.batteryPercent!!, 0.0)
    }

    @Test
    fun `invalid json throws a parse exception`() {
        assertThrows(StateParseException::class.java) {
            StateParser.parse("not json")
        }
    }

    @Test
    fun `absent battery health is not reported`() {
        val result = StateParser.parseDetailed("""{"connected": true}""")

        assertNull(result.state.batteryHealthPercent)
        assertEquals("absent", result.batteryHealth.reason)
    }

    @Test
    fun `zero battery health is a sentinel, not zero percent`() {
        val result = StateParser.parseDetailed(
            """{"connected": true, "battery_health_percent": 0}""",
        )

        assertNull(result.state.batteryHealthPercent)
        assertEquals("invalid", result.batteryHealth.reason)
        assertEquals(listOf("battery_health_percent=0"), result.batteryHealth.rawValues)
    }

    @Test
    fun `garbage battery health is not reported`() {
        listOf("\"garbage\"", "\"\"", "-5", "250").forEach { raw ->
            val result = StateParser.parseDetailed(
                """{"connected": true, "battery_health_percent": $raw}""",
            )
            assertNull("raw $raw", result.state.batteryHealthPercent)
            assertEquals("raw $raw", "invalid", result.batteryHealth.reason)
        }
    }

    @Test
    fun `a null battery health field is treated as absent`() {
        val result = StateParser.parseDetailed(
            """{"connected": true, "battery_health_percent": null}""",
        )

        assertNull(result.state.batteryHealthPercent)
        assertEquals("absent", result.batteryHealth.reason)
    }

    @Test
    fun `a plausible battery health is kept`() {
        val result = StateParser.parseDetailed(
            """{"connected": true, "battery_health_percent": 97.5}""",
        )

        assertEquals(97.5, result.state.batteryHealthPercent!!, 0.0)
        assertEquals("ok", result.batteryHealth.reason)
    }

    @Test
    fun `disagreeing battery health sources are shown as unknown`() {
        val result = StateParser.parseDetailed(
            """
            {"connected": true,
             "battery_health_percent": 60,
             "soc_last_values": {"BMS_Health": 90, "Display_SoC": 82}}
            """.trimIndent(),
        )

        assertNull(result.state.batteryHealthPercent)
        assertEquals("sources disagree", result.batteryHealth.reason)
        assertTrue(result.batteryHealth.rawValues.any { it.startsWith("soc_last_values.BMS_Health=") })
    }

    @Test
    fun `agreeing battery health sources keep the value`() {
        val result = StateParser.parseDetailed(
            """
            {"connected": true,
             "battery_health_percent": 91.0,
             "soc_last_values": {"BMS_Health": 91.4}}
            """.trimIndent(),
        )

        assertEquals(91.0, result.state.batteryHealthPercent!!, 1e-9)
    }

    private companion object {
        val FULL_STATE = """
            {
              "connected": true,
              "app_version": "0.3.7",
              "build_number": 9,
              "vehicle_data_available": true,
              "telemetry_status": "active",
              "can_registration_status": "registered",
              "host": "192.168.1.42",
              "last_frame": "0x352",
              "last_raw_frame_id": "0x123",
              "last_can_packet_at": "2026-12-14T10:00:00Z",
              "last_decoded_frame_at": "2026-12-14T10:00:00Z",
              "last_vehicle_frame_at": "2026-12-14T10:00:00Z",
              "battery_percent": 82.5,
              "battery_percent_source": "Display_SoC",
              "battery_health_percent": null,
              "range_km": 41.2,
              "range_eco_km": 48.0,
              "range_sport_km": 35.5,
              "motor_current": 12.3,
              "speed_kmh": 24.7,
              "odometer_km": 1234.5,
              "pack_voltage": 57.8,
              "battery_current": -5.2,
              "charging_current_a": null,
              "charging_voltage_v": null,
              "charging_power_w": null,
              "motor_temperature_c": 35.0,
              "controller_temperature_c": 33.5,
              "pack_temperature_c": 30.1,
              "pack_temperature_min_c": 29.0,
              "pack_temperature_max_c": 31.0,
              "pdu_temperature_c": 32.0,
              "balancing_temperature_c": null,
              "charging_rate_percent": null,
              "charging": false,
              "charger_plugged_in": false,
              "charge_time_to_80_slow_min": null,
              "charge_time_to_full_slow_min": null,
              "cell_voltage_min_v": 4.02,
              "cell_voltage_max_v": 4.1,
              "cell_voltage_delta_mv": 80.0,
              "cell_voltage_delta_v": 0.08,
              "cell_voltage_delta_reported_mv": 80.0,
              "locked": true,
              "side_stand_up": true,
              "front_brake_pressed": false,
              "rear_brake_pressed": false,
              "vehicle_state": "standby",
              "faults": ["BMS_Overvoltage", "MCU_Overheat"],
              "frames_per_second": 120,
              "can_packets_total": 5000,
              "decoded_frames_total": 4800,
              "can_frame_counts_60s": {"0x352": 120, "0x120": 60},
              "soc_frame_counts": {"display_soc": 120, "overall_soc": 60},
              "soc_last_values": {"Display_SoC": 82.5, "Overall_SOC": 83.0},
              "updated_at": "2026-12-14T10:00:01Z"
            }
        """.trimIndent()
    }
}
