package com.s1scope.mobile.ui

import com.s1scope.mobile.data.ScooterLocationUri
import com.s1scope.mobile.data.ScooterState
import java.util.Locale

/** Placeholder rendered in place of a value the scooter did not report. */
const val TELEMETRY_PLACEHOLDER: String = "–"

/**
 * Fixed label/value rows for the live telemetry sections.
 *
 * Every builder always returns the same labels in the same order, with
 * [TELEMETRY_PLACEHOLDER] (or "Not reported" for battery health) for null
 * values. Rows must never be omitted based on the current sample: field
 * logs show individual fields flickering in and out between polls (the
 * state is a fresh object every ~2s), and adding/removing rows shifts the
 * whole card list up and down — the visible flicker/jump on the home
 * screen. A stable row set also lets `SignalList` key rows by label.
 *
 * Pure (no Compose) so the fixed-row contract is unit-testable on the JVM.
 */

private fun MutableList<Pair<String, String>>.metric(
    label: String,
    value: Double?,
    suffix: String = "",
    decimals: Int = 1,
) {
    add(label to (value?.let { "%.${decimals}f%s".format(Locale.US, it, suffix) }
        ?: TELEMETRY_PLACEHOLDER))
}

private fun MutableList<Pair<String, String>>.flag(
    label: String,
    value: Boolean?,
    trueText: String = "Yes",
    falseText: String = "No",
) {
    add(
        label to when (value) {
            null -> TELEMETRY_PLACEHOLDER
            true -> trueText
            else -> falseText
        },
    )
}

/**
 * Active faults the user has not permanently dismissed yet. Dismissal is per
 * fault name: a new future fault still produces an alert.
 */
fun unignoredFaults(activeFaults: List<String>, ignoredFaults: Set<String>): List<String> =
    activeFaults.filter { it.isNotBlank() && it !in ignoredFaults }

/**
 * Battery rows. With [showAdvanced] off only the compact core set is shown;
 * [estimatedSoHPercent] comes from the coulomb-counting estimator and is
 * rendered as a stable placeholder when there is not enough data yet.
 */
fun batteryItems(
    state: ScooterState,
    estimatedSoHPercent: Double? = null,
    showAdvanced: Boolean = false,
): List<Pair<String, String>> = buildList {
    metric("State of charge", state.batteryPercent, " %", 1)
    add(
        "Estimated SoH" to (estimatedSoHPercent
            ?.let { "%.1f %%".format(Locale.US, it) }
            ?: TELEMETRY_PLACEHOLDER),
    )
    if (showAdvanced) {
        add("SoC source" to (state.batteryPercentSource ?: TELEMETRY_PLACEHOLDER))
        // The BMS does not implement SOH on every model; say so instead of
        // showing a sentinel. The row itself is always present (and the value
        // is hysteresis-held upstream), so it cannot flap in and out.
        val health = state.batteryHealthPercent
            ?.let { "%.1f %%".format(Locale.US, it) }
            ?: "Not reported"
        add("BMS reported SoH" to health)
    }
    metric("Pack voltage", state.packVoltage, " V", 1)
    if (showAdvanced) {
        metric("Battery current", state.batteryCurrent, " A", 2)
        metric("Motor current", state.motorCurrent, " A", 2)
        metric("Cell voltage min", state.cellVoltageMinV, " V", 3)
        metric("Cell voltage max", state.cellVoltageMaxV, " V", 3)
    }
    metric("Cell delta", state.cellVoltageDeltaMv, " mV", 0)
    if (showAdvanced) {
        metric("Range eco", state.rangeEcoKm, " km", 1)
        metric("Range sport", state.rangeSportKm, " km", 1)
    }
}

/**
 * Compact summary rows for the "last synced" home fallback (the newest record
 * in the phone's ledger). Only fields the ledger stores are listed; a value
 * the ledger does not keep for that record stays the usual placeholder.
 */
fun lastSyncedItems(state: ScooterState): List<Pair<String, String>> = buildList {
    metric("State of charge", state.batteryPercent, " %", 1)
    metric("Pack voltage", state.packVoltage, " V", 1)
    metric("Odometer", state.odometerKm, " km", 1)
    metric("Last speed", state.speedKmh, " km/h", 1)
    metric("Battery current", state.batteryCurrent, " A", 2)
    metric("Charging current", state.chargingCurrentA, " A", 2)
    metric("Charging voltage", state.chargingVoltageV, " V", 1)
    metric("Pack temperature", state.packTemperatureC, " °C", 1)
}

fun chargingItems(
    state: ScooterState,
    showAdvanced: Boolean = false,
): List<Pair<String, String>> = buildList {
    flag("Charging", state.charging)
    flag("Charger plugged in", state.chargerPluggedIn)
    metric("Charging power", state.chargingPowerW, " W", 0)
    if (showAdvanced) {
        metric("Charging current", state.chargingCurrentA, " A", 2)
        metric("Charging voltage", state.chargingVoltageV, " V", 1)
    }
    metric("Time to 80% (slow)", state.chargeTimeTo80SlowMin, " min", 0)
    metric("Time to full (slow)", state.chargeTimeToFullSlowMin, " min", 0)
}

fun temperatureItems(state: ScooterState): List<Pair<String, String>> = buildList {
    metric("Motor", state.motorTemperatureC, " °C", 1)
    metric("Controller", state.controllerTemperatureC, " °C", 1)
    metric("Pack", state.packTemperatureC, " °C", 1)
    metric("Pack min", state.packTemperatureMinC, " °C", 1)
    metric("Pack max", state.packTemperatureMaxC, " °C", 1)
    metric("PDU", state.pduTemperatureC, " °C", 1)
    metric("Balancing", state.balancingTemperatureC, " °C", 1)
}

fun vehicleItems(state: ScooterState): List<Pair<String, String>> = buildList {
    flag("Locked", state.locked)
    flag("Side stand", state.sideStandUp, trueText = "Up", falseText = "Down")
    flag("Front brake", state.frontBrakePressed, trueText = "Pressed", falseText = "Released")
    flag("Rear brake", state.rearBrakePressed, trueText = "Pressed", falseText = "Released")
    add("Vehicle state" to (state.vehicleState ?: TELEMETRY_PLACEHOLDER))
    add("Faults" to if (state.faults.isEmpty()) "None" else state.faults.joinToString(", "))
}

fun linkItems(state: ScooterState): List<Pair<String, String>> = buildList {
    add("Reported host" to (state.host ?: TELEMETRY_PLACEHOLDER))
    add("Frames/s" to (state.framesPerSecond?.toString() ?: TELEMETRY_PLACEHOLDER))
    add("CAN packets" to (state.canPacketsTotal?.toString() ?: TELEMETRY_PLACEHOLDER))
    add("Decoded frames" to (state.decodedFramesTotal?.toString() ?: TELEMETRY_PLACEHOLDER))
    add("Last frame id" to (state.lastRawFrameId ?: TELEMETRY_PLACEHOLDER))
    add("Last vehicle frame" to (state.lastVehicleFrameAt ?: TELEMETRY_PLACEHOLDER))
    add(
        "Service version" to (state.appVersion?.let { version ->
            state.buildNumber?.let { "$version ($it)" } ?: version
        } ?: TELEMETRY_PLACEHOLDER),
    )
    add("Scooter updated at" to (state.updatedAt ?: TELEMETRY_PLACEHOLDER))
}

fun locationItems(
    state: ScooterState,
    showAdvanced: Boolean = false,
): List<Pair<String, String>> = buildList {
    add(
        "Latitude" to (state.latitude
            ?.let { ScooterLocationUri.formatCoordinate(it) }
            ?: TELEMETRY_PLACEHOLDER),
    )
    add(
        "Longitude" to (state.longitude
            ?.let { ScooterLocationUri.formatCoordinate(it) }
            ?: TELEMETRY_PLACEHOLDER),
    )
    if (!showAdvanced) return@buildList
    add(
        "Accuracy" to (state.locationAccuracyM
            ?.let { "%.1f m".format(Locale.US, it) }
            ?: TELEMETRY_PLACEHOLDER),
    )
    add(
        "Altitude" to (state.locationAltitudeM
            ?.let { "%.1f m".format(Locale.US, it) }
            ?: TELEMETRY_PLACEHOLDER),
    )
    add("Provider" to (state.locationProvider ?: TELEMETRY_PLACEHOLDER))
    add(
        "Fix age" to (state.locationFixAgeS
            ?.let { "%.1f s".format(Locale.US, it) }
            ?: TELEMETRY_PLACEHOLDER),
    )
    add(
        "Speed" to (state.locationSpeedKmh
            ?.let { "%.1f km/h".format(Locale.US, it) }
            ?: TELEMETRY_PLACEHOLDER),
    )
    add(
        "Bearing" to (state.locationBearingDeg
            ?.let { "%.0f°".format(Locale.US, it) }
            ?: TELEMETRY_PLACEHOLDER),
    )
}
