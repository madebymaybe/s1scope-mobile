package com.s1scope.mobile.ui

import com.s1scope.mobile.data.ScooterState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fixed-row contract: every section always renders the same labels in the
 * same order, with "–" for unreported values, so a poll that drops a field
 * cannot add/remove a row and shift the list (the home-screen flicker).
 */
class TelemetryItemsTest {

    private val empty = ScooterState()
    private val full = ScooterState(
        connected = true,
        appVersion = "0.3.7",
        buildNumber = 9,
        host = "192.168.1.42",
        batteryPercent = 82.5,
        batteryPercentSource = "Display_SoC",
        batteryHealthPercent = 97.5,
        rangeEcoKm = 48.0,
        rangeSportKm = 35.5,
        packVoltage = 57.8,
        batteryCurrent = -5.2,
        chargingCurrentA = 1.5,
        chargingVoltageV = 58.0,
        chargingPowerW = 87.0,
        motorTemperatureC = 35.0,
        controllerTemperatureC = 33.5,
        packTemperatureC = 30.1,
        packTemperatureMinC = 29.0,
        packTemperatureMaxC = 31.0,
        pduTemperatureC = 32.0,
        balancingTemperatureC = 28.0,
        chargingRatePercent = 12.0,
        charging = false,
        chargerPluggedIn = false,
        chargeTimeTo80SlowMin = 40.0,
        chargeTimeToFullSlowMin = 90.0,
        cellVoltageMinV = 4.02,
        cellVoltageMaxV = 4.10,
        cellVoltageDeltaMv = 80.0,
        motorCurrent = 12.3,
        locked = true,
        sideStandUp = true,
        frontBrakePressed = false,
        rearBrakePressed = true,
        vehicleState = "standby",
        faults = listOf("BMS_Overvoltage"),
        framesPerSecond = 120,
        canPacketsTotal = 5000L,
        decodedFramesTotal = 4800L,
        lastRawFrameId = "0x123",
        lastVehicleFrameAt = "2026-12-16T00:00:00Z",
        updatedAt = "2026-12-16T00:00:01Z",
        latitude = 18.52,
        longitude = 73.85,
        locationAccuracyM = 5.0,
        locationAltitudeM = 560.0,
        locationProvider = "gps",
        locationFixAgeS = 1.0,
        locationSpeedKmh = 0.0,
        locationBearingDeg = 90.0,
    )

    @Test
    fun `empty state still returns the full fixed row sets`() {
        assertEquals(BATTERY_LABELS, batteryItems(empty).map { it.first })
        assertEquals(CHARGING_LABELS, chargingItems(empty).map { it.first })
        assertEquals(TEMPERATURE_LABELS, temperatureItems(empty).map { it.first })
        assertEquals(VEHICLE_LABELS, vehicleItems(empty).map { it.first })
        assertEquals(LINK_LABELS, linkItems(empty).map { it.first })
        assertEquals(LOCATION_LABELS, locationItems(empty).map { it.first })
    }

    @Test
    fun `full and empty states return identical label sequences`() {
        // The anti-flicker property: values may come and go between polls,
        // the row set (labels, order, count) may not.
        assertEquals(batteryItems(full).map { it.first }, batteryItems(empty).map { it.first })
        assertEquals(chargingItems(full).map { it.first }, chargingItems(empty).map { it.first })
        assertEquals(
            temperatureItems(full).map { it.first },
            temperatureItems(empty).map { it.first },
        )
        assertEquals(vehicleItems(full).map { it.first }, vehicleItems(empty).map { it.first })
        assertEquals(linkItems(full).map { it.first }, linkItems(empty).map { it.first })
        assertEquals(locationItems(full).map { it.first }, locationItems(empty).map { it.first })
    }

    @Test
    fun `null values render as the placeholder, present values render formatted`() {
        val battery = batteryItems(empty).toMap()
        assertEquals(TELEMETRY_PLACEHOLDER, battery["State of charge"])
        assertEquals(TELEMETRY_PLACEHOLDER, battery["SoC source"])
        // Battery health keeps its explanatory text instead of the dash.
        assertEquals("Not reported", battery["Battery health"])
        assertEquals(TELEMETRY_PLACEHOLDER, battery["Pack voltage"])

        val fullBattery = batteryItems(full).toMap()
        assertEquals("82.5 %", fullBattery["State of charge"])
        assertEquals("Display_SoC", fullBattery["SoC source"])
        assertEquals("97.5 %", fullBattery["Battery health"])

        val charging = chargingItems(empty).toMap()
        assertEquals(TELEMETRY_PLACEHOLDER, charging["Charging"])
        assertEquals("No", chargingItems(full).toMap()["Charging"])
    }

    @Test
    fun `labels are unique within each section for keyed rows`() {
        listOf(
            batteryItems(empty), chargingItems(empty), temperatureItems(empty),
            vehicleItems(empty), linkItems(empty), locationItems(empty),
        ).forEach { rows ->
            assertEquals(rows.map { it.first }.toSet().size, rows.size)
        }
        assertTrue(vehicleItems(empty).toMap()["Faults"] == "None")
    }

    private companion object {
        val BATTERY_LABELS = listOf(
            "State of charge", "SoC source", "Battery health", "Pack voltage",
            "Battery current", "Motor current", "Cell voltage min",
            "Cell voltage max", "Cell delta", "Range eco", "Range sport",
        )
        val CHARGING_LABELS = listOf(
            "Charging", "Charger plugged in", "Charging power",
            "Charging current", "Charging voltage", "Charging rate",
            "Time to 80% (slow)", "Time to full (slow)",
        )
        val TEMPERATURE_LABELS = listOf(
            "Motor", "Controller", "Pack", "Pack min", "Pack max", "PDU", "Balancing",
        )
        val VEHICLE_LABELS = listOf(
            "Locked", "Side stand", "Front brake", "Rear brake", "Vehicle state", "Faults",
        )
        val LINK_LABELS = listOf(
            "Reported host", "Frames/s", "CAN packets", "Decoded frames",
            "Last frame id", "Last vehicle frame", "Service version",
            "Scooter updated at",
        )
        val LOCATION_LABELS = listOf(
            "Latitude", "Longitude", "Accuracy", "Altitude", "Provider",
            "Fix age", "Speed", "Bearing",
        )
    }
}
