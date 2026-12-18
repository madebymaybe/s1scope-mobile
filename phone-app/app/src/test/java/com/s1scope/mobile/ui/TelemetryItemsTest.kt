package com.s1scope.mobile.ui

import com.s1scope.mobile.data.ScooterState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fixed-row contract: every section always renders the same labels in the
 * same order for a given mode, with "–" for unreported values, so a poll that
 * drops a field cannot add/remove a row and shift the list (the home-screen
 * flicker). Basic mode shows the compact core; advanced mode restores all
 * hidden detail.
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
        assertEquals(BATTERY_BASIC_LABELS, batteryItems(empty).map { it.first })
        assertEquals(CHARGING_BASIC_LABELS, chargingItems(empty).map { it.first })
        assertEquals(TEMPERATURE_LABELS, temperatureItems(empty).map { it.first })
        assertEquals(VEHICLE_LABELS, vehicleItems(empty).map { it.first })
        assertEquals(LINK_LABELS, linkItems(empty).map { it.first })
        assertEquals(LOCATION_BASIC_LABELS, locationItems(empty).map { it.first })
    }

    @Test
    fun `advanced mode returns the full expanded row sets`() {
        assertEquals(
            BATTERY_ADVANCED_LABELS,
            batteryItems(empty, showAdvanced = true).map { it.first },
        )
        assertEquals(
            CHARGING_ADVANCED_LABELS,
            chargingItems(empty, showAdvanced = true).map { it.first },
        )
        assertEquals(
            LOCATION_ADVANCED_LABELS,
            locationItems(empty, showAdvanced = true).map { it.first },
        )
        // Advanced only adds location rows, and never brings back charging rate.
        assertTrue(locationItems(empty, showAdvanced = true).size > locationItems(empty).size)
        assertFalse(
            chargingItems(empty, showAdvanced = true).any { it.first == "Charging rate" }
        )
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
        assertEquals(
            batteryItems(full, showAdvanced = true).map { it.first },
            batteryItems(empty, showAdvanced = true).map { it.first },
        )
    }

    @Test
    fun `null values render as the placeholder, present values render formatted`() {
        val battery = batteryItems(empty).toMap()
        assertEquals(TELEMETRY_PLACEHOLDER, battery["State of charge"])
        assertEquals(TELEMETRY_PLACEHOLDER, battery["Estimated SoH"])
        assertEquals(TELEMETRY_PLACEHOLDER, battery["Pack voltage"])
        assertEquals(TELEMETRY_PLACEHOLDER, battery["Cell delta"])

        val fullBattery = batteryItems(full, estimatedSoHPercent = 91.2).toMap()
        assertEquals("82.5 %", fullBattery["State of charge"])
        assertEquals("91.2 %", fullBattery["Estimated SoH"])

        val advancedBattery = batteryItems(full, showAdvanced = true).toMap()
        assertEquals("Display_SoC", advancedBattery["SoC source"])
        assertEquals("97.5 %", advancedBattery["BMS reported SoH"])
        assertEquals("Not reported", batteryItems(empty, showAdvanced = true).toMap()["BMS reported SoH"])

        val charging = chargingItems(empty).toMap()
        assertEquals(TELEMETRY_PLACEHOLDER, charging["Charging"])
        assertEquals("No", chargingItems(full).toMap()["Charging"])
    }

    @Test
    fun `labels are unique within each section for keyed rows`() {
        listOf(
            batteryItems(empty), batteryItems(empty, showAdvanced = true),
            chargingItems(empty), chargingItems(empty, showAdvanced = true),
            temperatureItems(empty),
            vehicleItems(empty), linkItems(empty),
            locationItems(empty), locationItems(empty, showAdvanced = true),
        ).forEach { rows ->
            assertEquals(rows.map { it.first }.toSet().size, rows.size)
        }
        assertTrue(vehicleItems(empty).toMap()["Faults"] == "None")
    }

    @Test
    fun `basic battery and charging rows hide the advanced detail`() {
        assertTrue(
            batteryItems(empty, showAdvanced = true).map { it.first }
                .containsAll(batteryItems(empty).map { it.first })
        )
        assertEquals(
            setOf("State of charge", "Estimated SoH", "Pack voltage", "Cell delta"),
            batteryItems(empty).map { it.first }.toSet(),
        )
        assertEquals(
            setOf(
                "Charging", "Charger plugged in", "Charging power",
                "Time to 80% (slow)", "Time to full (slow)",
            ),
            chargingItems(empty).map { it.first }.toSet(),
        )
        assertFalse(chargingItems(empty, showAdvanced = true).any { it.first == "Charging rate" })
    }

    @Test
    fun `ignored faults are filtered individually and new faults still show`() {
        val active = listOf("BMS_Overvoltage", "MCU_Overheat")
        assertEquals(active, unignoredFaults(active, emptySet()))
        assertEquals(
            listOf("MCU_Overheat"),
            unignoredFaults(active, setOf("BMS_Overvoltage")),
        )
        assertEquals(
            listOf("NEW_FAULT"),
            unignoredFaults(active + "NEW_FAULT", setOf("BMS_Overvoltage", "MCU_Overheat")),
        )
        assertTrue(unignoredFaults(active, active.toSet()).isEmpty())
    }

    private companion object {
        val BATTERY_BASIC_LABELS = listOf(
            "State of charge", "Estimated SoH", "Pack voltage", "Cell delta",
        )
        val BATTERY_ADVANCED_LABELS = listOf(
            "State of charge", "Estimated SoH", "SoC source", "BMS reported SoH",
            "Pack voltage", "Battery current", "Motor current", "Cell voltage min",
            "Cell voltage max", "Cell delta", "Range eco", "Range sport",
        )
        val CHARGING_BASIC_LABELS = listOf(
            "Charging", "Charger plugged in", "Charging power",
            "Time to 80% (slow)", "Time to full (slow)",
        )
        val CHARGING_ADVANCED_LABELS = listOf(
            "Charging", "Charger plugged in", "Charging power",
            "Charging current", "Charging voltage",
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
        val LOCATION_BASIC_LABELS = listOf("Latitude", "Longitude")
        val LOCATION_ADVANCED_LABELS = listOf(
            "Latitude", "Longitude", "Accuracy", "Altitude", "Provider",
            "Fix age", "Speed", "Bearing",
        )
    }
}
