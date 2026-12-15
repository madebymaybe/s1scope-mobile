package com.s1scope.mobile.data

/** Response of `GET /api/v1/health`. */
data class Health(
    val ok: Boolean,
    val connected: Boolean,
)

/**
 * Typed view of the JSON returned by `GET /api/v1/state`.
 *
 * Every field is optional because the scooter only publishes values it has
 * decoded so far; `null` means "not reported yet", which the UI renders as
 * a dash.
 */
data class ScooterState(
    val connected: Boolean = false,
    val appVersion: String? = null,
    val buildNumber: Int? = null,
    val vehicleDataAvailable: Boolean = false,
    val telemetryStatus: String? = null,
    val canRegistrationStatus: String? = null,
    val host: String? = null,
    val lastFrame: String? = null,
    val lastRawFrameId: String? = null,
    val lastCanPacketAt: String? = null,
    val lastDecodedFrameAt: String? = null,
    val lastVehicleFrameAt: String? = null,
    val batteryPercent: Double? = null,
    val batteryPercentSource: String? = null,
    val batteryHealthPercent: Double? = null,
    val rangeKm: Double? = null,
    val rangeEcoKm: Double? = null,
    val rangeSportKm: Double? = null,
    val motorCurrent: Double? = null,
    val speedKmh: Double? = null,
    val odometerKm: Double? = null,
    val packVoltage: Double? = null,
    val batteryCurrent: Double? = null,
    val chargingCurrentA: Double? = null,
    val chargingVoltageV: Double? = null,
    val chargingPowerW: Double? = null,
    val motorTemperatureC: Double? = null,
    val controllerTemperatureC: Double? = null,
    val packTemperatureC: Double? = null,
    val packTemperatureMinC: Double? = null,
    val packTemperatureMaxC: Double? = null,
    val pduTemperatureC: Double? = null,
    val balancingTemperatureC: Double? = null,
    val chargingRatePercent: Double? = null,
    val charging: Boolean? = null,
    val chargerPluggedIn: Boolean? = null,
    val chargeTimeTo80SlowMin: Double? = null,
    val chargeTimeToFullSlowMin: Double? = null,
    val cellVoltageMinV: Double? = null,
    val cellVoltageMaxV: Double? = null,
    val cellVoltageDeltaV: Double? = null,
    val cellVoltageDeltaMv: Double? = null,
    val cellVoltageDeltaReportedMv: Double? = null,
    val locked: Boolean? = null,
    val sideStandUp: Boolean? = null,
    val frontBrakePressed: Boolean? = null,
    val rearBrakePressed: Boolean? = null,
    val vehicleState: String? = null,
    val faults: List<String> = emptyList(),
    val framesPerSecond: Int? = null,
    val canPacketsTotal: Long? = null,
    val decodedFramesTotal: Long? = null,
    val canFrameCounts60s: Map<String, Int> = emptyMap(),
    val socFrameCounts: Map<String, Long> = emptyMap(),
    val socLastValues: Map<String, Double> = emptyMap(),
    val updatedAt: String? = null,
    // Live location as reported by the scooter; null means no fix/value
    // reported yet. Coordinates are shown exactly as reported (no platform
    // offset correction in this slice).
    val latitude: Double? = null,
    val longitude: Double? = null,
    val locationAccuracyM: Double? = null,
    val locationAltitudeM: Double? = null,
    val locationSpeedKmh: Double? = null,
    val locationBearingDeg: Double? = null,
    val locationFixAgeS: Double? = null,
    val locationProvider: String? = null,
)
