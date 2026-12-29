package com.s1scope.mobile.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** The last state the phone observed, with the wall-clock time it was observed. */
data class LastKnownSnapshot(
    val state: ScooterState,
    val savedAtMillis: Long,
)

/**
 * Pure JSON codec for the persisted last-known state snapshot.
 *
 * The snapshot is written in the same key names as the scooter's
 * `GET /api/v1/state` response and restored through [StateParser], so the
 * restored object goes through the same sanitising/validation path as a live
 * response. Only the display-relevant fields are kept: the diagnostic maps
 * (`soc_last_values`, frame counts) are large and not needed on the home
 * screen.
 */
object LastKnownStateCodec {
    const val VERSION: Int = 1

    private const val KEY_VERSION = "version"
    private const val KEY_SAVED_AT = "saved_at_ms"
    private const val KEY_STATE = "state"

    fun encode(state: ScooterState, savedAtMillis: Long): String =
        JSONObject()
            .put(KEY_VERSION, VERSION)
            .put(KEY_SAVED_AT, savedAtMillis)
            .put(KEY_STATE, stateToJson(state))
            .toString()

    fun decode(raw: String): LastKnownSnapshot? {
        val root = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return null
        }
        if (root.optInt(KEY_VERSION, -1) != VERSION) return null
        val savedAt = root.optLong(KEY_SAVED_AT, 0L)
        if (savedAt <= 0L) return null
        val stateJson = root.optJSONObject(KEY_STATE) ?: return null
        val state = try {
            StateParser.parse(stateJson.toString())
        } catch (_: Exception) {
            return null
        }
        return LastKnownSnapshot(state, savedAt)
    }

    /** Serialises the display fields of [state] using the state API's key names. */
    private fun stateToJson(state: ScooterState): JSONObject = JSONObject().apply {
        put("connected", state.connected)
        text("app_version", state.appVersion)
        number("build_number", state.buildNumber?.toLong())
        put("vehicle_data_available", state.vehicleDataAvailable)
        text("telemetry_status", state.telemetryStatus)
        text("can_registration_status", state.canRegistrationStatus)
        text("host", state.host)
        text("last_frame", state.lastFrame)
        text("last_raw_frame_id", state.lastRawFrameId)
        text("last_can_packet_at", state.lastCanPacketAt)
        text("last_decoded_frame_at", state.lastDecodedFrameAt)
        text("last_vehicle_frame_at", state.lastVehicleFrameAt)
        decimal("battery_percent", state.batteryPercent)
        text("battery_percent_source", state.batteryPercentSource)
        decimal("battery_health_percent", state.batteryHealthPercent)
        decimal("range_km", state.rangeKm)
        decimal("range_eco_km", state.rangeEcoKm)
        decimal("range_sport_km", state.rangeSportKm)
        decimal("motor_current", state.motorCurrent)
        decimal("speed_kmh", state.speedKmh)
        decimal("odometer_km", state.odometerKm)
        decimal("pack_voltage", state.packVoltage)
        decimal("battery_current", state.batteryCurrent)
        decimal("charging_current_a", state.chargingCurrentA)
        decimal("charging_voltage_v", state.chargingVoltageV)
        decimal("charging_power_w", state.chargingPowerW)
        decimal("motor_temperature_c", state.motorTemperatureC)
        decimal("controller_temperature_c", state.controllerTemperatureC)
        decimal("pack_temperature_c", state.packTemperatureC)
        decimal("pack_temperature_min_c", state.packTemperatureMinC)
        decimal("pack_temperature_max_c", state.packTemperatureMaxC)
        decimal("pdu_temperature_c", state.pduTemperatureC)
        decimal("balancing_temperature_c", state.balancingTemperatureC)
        flag("charging", state.charging)
        flag("charger_plugged_in", state.chargerPluggedIn)
        decimal("charge_time_to_80_slow_min", state.chargeTimeTo80SlowMin)
        decimal("charge_time_to_full_slow_min", state.chargeTimeToFullSlowMin)
        decimal("cell_voltage_min_v", state.cellVoltageMinV)
        decimal("cell_voltage_max_v", state.cellVoltageMaxV)
        decimal("cell_voltage_delta_v", state.cellVoltageDeltaV)
        decimal("cell_voltage_delta_mv", state.cellVoltageDeltaMv)
        decimal("cell_voltage_delta_reported_mv", state.cellVoltageDeltaReportedMv)
        flag("locked", state.locked)
        flag("side_stand_up", state.sideStandUp)
        flag("front_brake_pressed", state.frontBrakePressed)
        flag("rear_brake_pressed", state.rearBrakePressed)
        text("vehicle_state", state.vehicleState)
        if (state.faults.isNotEmpty()) put("faults", JSONArray(state.faults))
        number("frames_per_second", state.framesPerSecond?.toLong())
        number("can_packets_total", state.canPacketsTotal)
        number("decoded_frames_total", state.decodedFramesTotal)
        text("updated_at", state.updatedAt)
        decimal("latitude", state.latitude)
        decimal("longitude", state.longitude)
        decimal("location_accuracy_m", state.locationAccuracyM)
        decimal("location_altitude_m", state.locationAltitudeM)
        decimal("location_speed_kmh", state.locationSpeedKmh)
        decimal("location_bearing_deg", state.locationBearingDeg)
        decimal("location_fix_age_s", state.locationFixAgeS)
        text("location_provider", state.locationProvider)
    }

    private fun JSONObject.text(key: String, value: String?) {
        if (!value.isNullOrEmpty()) put(key, value)
    }

    private fun JSONObject.number(key: String, value: Long?) {
        if (value != null) put(key, value)
    }

    private fun JSONObject.decimal(key: String, value: Double?) {
        if (value != null && value.isFinite()) put(key, value)
    }

    private fun JSONObject.flag(key: String, value: Boolean?) {
        if (value != null) put(key, value)
    }
}

/**
 * Throttled SharedPreferences store for [LastKnownSnapshot].
 *
 * The home screen persists the last state it observed so a restart while the
 * scooter is asleep still shows values with an honest age instead of the
 * "waiting for scooter data" placeholder. Writes are throttled because the
 * poll loop lands a fresh state every couple of seconds.
 */
class LastKnownStateStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("s1scope_last_known", Context.MODE_PRIVATE)
    private var lastSavedAtMillis = 0L

    fun load(): LastKnownSnapshot? =
        prefs.getString(KEY_SNAPSHOT, null)?.let(LastKnownStateCodec::decode)

    /** Saves at most once per [MIN_INTERVAL_MS] of observed-state time. */
    fun saveIfDue(state: ScooterState, observedAtMillis: Long) {
        if (observedAtMillis <= 0L) return
        if (lastSavedAtMillis > 0L &&
            observedAtMillis - lastSavedAtMillis < MIN_INTERVAL_MS
        ) {
            return
        }
        saveNow(state, observedAtMillis)
    }

    fun saveNow(state: ScooterState, observedAtMillis: Long) {
        if (observedAtMillis <= 0L) return
        val encoded = LastKnownStateCodec.encode(state, observedAtMillis)
        prefs.edit().putString(KEY_SNAPSHOT, encoded).apply()
        lastSavedAtMillis = observedAtMillis
    }

    companion object {
        const val MIN_INTERVAL_MS = 30_000L
        private const val KEY_SNAPSHOT = "snapshot"
    }
}
