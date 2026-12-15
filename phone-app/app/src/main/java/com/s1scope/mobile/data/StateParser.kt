package com.s1scope.mobile.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Raised when the scooter returns a body that is not valid state JSON. */
class StateParseException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/** Parsed state plus log-safe diagnostics (no raw payload). */
data class StateParseResult(
    val state: ScooterState,
    val presentFieldCount: Int,
    val unknownKeys: List<String>,
    val batteryHealth: BatteryHealth.Reading,
)

/**
 * Parses the read-only `/api/v1/state` payload.
 *
 * The payload is a flat object plus a few nested maps. Unknown keys are
 * ignored on purpose so that a newer scooter firmware cannot break the app.
 */
object StateParser {

    fun parse(json: String): ScooterState = parseDetailed(json).state

    /**
     * Parse plus a few non-sensitive diagnostics for the poll log: how many
     * fields were present and which keys this app version does not know yet.
     * The raw payload is deliberately not retained.
     */
    fun parseDetailed(json: String): StateParseResult {
        val obj = try {
            JSONObject(json)
        } catch (error: JSONException) {
            throw StateParseException("State response is not valid JSON", error)
        }
        val batteryHealth = BatteryHealth.resolve(healthCandidates(obj))
        val state = ScooterState(
            connected = obj.optBoolean("connected", false),
            appVersion = obj.stringOrNull("app_version"),
            buildNumber = obj.intOrNull("build_number"),
            vehicleDataAvailable = obj.optBoolean("vehicle_data_available", false),
            telemetryStatus = obj.stringOrNull("telemetry_status"),
            canRegistrationStatus = obj.stringOrNull("can_registration_status"),
            host = obj.stringOrNull("host"),
            lastFrame = obj.stringOrNull("last_frame"),
            lastRawFrameId = obj.stringOrNull("last_raw_frame_id"),
            lastCanPacketAt = obj.stringOrNull("last_can_packet_at"),
            lastDecodedFrameAt = obj.stringOrNull("last_decoded_frame_at"),
            lastVehicleFrameAt = obj.stringOrNull("last_vehicle_frame_at"),
            batteryPercent = obj.doubleOrNull("battery_percent"),
            batteryPercentSource = obj.stringOrNull("battery_percent_source"),
            batteryHealthPercent = batteryHealth.percent,
            rangeKm = obj.doubleOrNull("range_km"),
            rangeEcoKm = obj.doubleOrNull("range_eco_km"),
            rangeSportKm = obj.doubleOrNull("range_sport_km"),
            motorCurrent = obj.doubleOrNull("motor_current"),
            speedKmh = obj.doubleOrNull("speed_kmh"),
            odometerKm = obj.doubleOrNull("odometer_km"),
            packVoltage = obj.doubleOrNull("pack_voltage"),
            batteryCurrent = obj.doubleOrNull("battery_current"),
            chargingCurrentA = obj.doubleOrNull("charging_current_a"),
            chargingVoltageV = obj.doubleOrNull("charging_voltage_v"),
            chargingPowerW = obj.doubleOrNull("charging_power_w"),
            motorTemperatureC = obj.doubleOrNull("motor_temperature_c"),
            controllerTemperatureC = obj.doubleOrNull("controller_temperature_c"),
            packTemperatureC = obj.doubleOrNull("pack_temperature_c"),
            packTemperatureMinC = obj.doubleOrNull("pack_temperature_min_c"),
            packTemperatureMaxC = obj.doubleOrNull("pack_temperature_max_c"),
            pduTemperatureC = obj.doubleOrNull("pdu_temperature_c"),
            balancingTemperatureC = obj.doubleOrNull("balancing_temperature_c"),
            chargingRatePercent = obj.doubleOrNull("charging_rate_percent"),
            charging = obj.booleanOrNull("charging"),
            chargerPluggedIn = obj.booleanOrNull("charger_plugged_in"),
            chargeTimeTo80SlowMin = obj.doubleOrNull("charge_time_to_80_slow_min"),
            chargeTimeToFullSlowMin = obj.doubleOrNull("charge_time_to_full_slow_min"),
            cellVoltageMinV = obj.doubleOrNull("cell_voltage_min_v"),
            cellVoltageMaxV = obj.doubleOrNull("cell_voltage_max_v"),
            cellVoltageDeltaV = obj.doubleOrNull("cell_voltage_delta_v"),
            cellVoltageDeltaMv = obj.doubleOrNull("cell_voltage_delta_mv"),
            cellVoltageDeltaReportedMv = obj.doubleOrNull("cell_voltage_delta_reported_mv"),
            locked = obj.booleanOrNull("locked"),
            sideStandUp = obj.booleanOrNull("side_stand_up"),
            frontBrakePressed = obj.booleanOrNull("front_brake_pressed"),
            rearBrakePressed = obj.booleanOrNull("rear_brake_pressed"),
            vehicleState = obj.stringOrNull("vehicle_state"),
            faults = obj.stringList("faults"),
            framesPerSecond = obj.intOrNull("frames_per_second"),
            canPacketsTotal = obj.longOrNull("can_packets_total"),
            decodedFramesTotal = obj.longOrNull("decoded_frames_total"),
            canFrameCounts60s = obj.intMap("can_frame_counts_60s"),
            socFrameCounts = obj.longMap("soc_frame_counts"),
            socLastValues = obj.doubleMap("soc_last_values"),
            updatedAt = obj.stringOrNull("updated_at"),
            // Out-of-range/non-finite coordinates are dropped (treated as
            // "no fix"); the remaining fields use the usual safe helpers,
            // so null/missing/malformed values stay null instead of throwing.
            latitude = obj.doubleOrNull("latitude")
                ?.takeIf { it.isFinite() && it in -90.0..90.0 },
            longitude = obj.doubleOrNull("longitude")
                ?.takeIf { it.isFinite() && it in -180.0..180.0 },
            locationAccuracyM = obj.doubleOrNull("location_accuracy_m"),
            locationAltitudeM = obj.doubleOrNull("location_altitude_m"),
            locationSpeedKmh = obj.doubleOrNull("location_speed_kmh"),
            locationBearingDeg = obj.doubleOrNull("location_bearing_deg"),
            locationFixAgeS = obj.doubleOrNull("location_fix_age_s"),
            locationProvider = obj.stringOrNull("location_provider"),
        )
        val keys = obj.keys().asSequence().toList()
        return StateParseResult(
            state = state,
            presentFieldCount = keys.count { !obj.isNull(it) },
            unknownKeys = keys.filter { it !in KNOWN_KEYS }.sorted(),
            batteryHealth = batteryHealth,
        )
    }

    /**
     * Raw health values from every field that may carry them: the dedicated
     * field plus any "health"/"SOH"-named entry in the per-source map. The
     * values are passed through untouched so [BatteryHealth] can sanitise
     * them and the poll log can show what the BMS actually said.
     */
    private fun healthCandidates(obj: JSONObject): List<Pair<String, Any?>> = buildList {
        add("battery_health_percent" to obj.rawOrNull("battery_health_percent"))
        val soc = obj.optJSONObject("soc_last_values") ?: return@buildList
        val names = soc.keys()
        while (names.hasNext()) {
            val name = names.next()
            if (!soc.isNull(name) && isHealthKey(name)) {
                add("soc_last_values.$name" to soc.opt(name))
            }
        }
    }

    private fun isHealthKey(key: String): Boolean {
        val normalized = key.lowercase().filter { it.isLetterOrDigit() }
        return "health" in normalized || "soh" in normalized
    }

    private fun JSONObject.present(key: String): Boolean = has(key) && !isNull(key)

    /** The raw JSON value (number, string, …) or null when absent. */
    private fun JSONObject.rawOrNull(key: String): Any? = if (present(key)) opt(key) else null

    private fun JSONObject.stringOrNull(key: String): String? =
        if (present(key)) optString(key).takeIf { it.isNotEmpty() } else null

    private fun JSONObject.doubleOrNull(key: String): Double? =
        if (present(key)) optDouble(key).takeIf { !it.isNaN() } else null

    private fun JSONObject.intOrNull(key: String): Int? =
        if (present(key)) optInt(key) else null

    private fun JSONObject.longOrNull(key: String): Long? =
        if (present(key)) optLong(key) else null

    private fun JSONObject.booleanOrNull(key: String): Boolean? =
        if (present(key)) optBoolean(key) else null

    private fun JSONObject.stringList(key: String): List<String> {
        val array: JSONArray = optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            array.optString(index).takeIf { it.isNotEmpty() }
        }
    }

    private fun JSONObject.intMap(key: String): Map<String, Int> {
        val nested = optJSONObject(key) ?: return emptyMap()
        return buildMap {
            val keys = nested.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                if (!nested.isNull(name)) put(name, nested.optInt(name))
            }
        }
    }

    private fun JSONObject.longMap(key: String): Map<String, Long> {
        val nested = optJSONObject(key) ?: return emptyMap()
        return buildMap {
            val keys = nested.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                if (!nested.isNull(name)) put(name, nested.optLong(name))
            }
        }
    }

    private fun JSONObject.doubleMap(key: String): Map<String, Double> {
        val nested = optJSONObject(key) ?: return emptyMap()
        return buildMap {
            val keys = nested.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                if (!nested.isNull(name)) {
                    val value = nested.optDouble(name)
                    if (!value.isNaN()) put(name, value)
                }
            }
        }
    }

    /**
     * Keys this app understands. Anything else is reported (as a name only)
     * in the poll log so a newer scooter firmware is visible without dumping
     * the payload.
     */
    private val KNOWN_KEYS: Set<String> = setOf(
        "connected", "app_version", "build_number", "vehicle_data_available",
        "telemetry_status", "can_registration_status", "host", "last_frame",
        "last_raw_frame_id", "last_can_packet_at", "last_decoded_frame_at",
        "last_vehicle_frame_at", "battery_percent", "battery_percent_source",
        "battery_health_percent", "range_km", "range_eco_km", "range_sport_km",
        "motor_current", "speed_kmh", "odometer_km", "pack_voltage",
        "battery_current", "charging_current_a", "charging_voltage_v",
        "charging_power_w", "motor_temperature_c", "controller_temperature_c",
        "pack_temperature_c", "pack_temperature_min_c", "pack_temperature_max_c",
        "pdu_temperature_c", "balancing_temperature_c", "charging_rate_percent",
        "charging", "charger_plugged_in", "charge_time_to_80_slow_min",
        "charge_time_to_full_slow_min", "cell_voltage_min_v", "cell_voltage_max_v",
        "cell_voltage_delta_v", "cell_voltage_delta_mv",
        "cell_voltage_delta_reported_mv", "locked", "side_stand_up",
        "front_brake_pressed", "rear_brake_pressed", "vehicle_state", "faults",
        "frames_per_second", "can_packets_total", "decoded_frames_total",
        "can_frame_counts_60s", "soc_frame_counts", "soc_last_values", "updated_at",
        "latitude", "longitude", "location_accuracy_m", "location_altitude_m",
        "location_speed_kmh", "location_bearing_deg", "location_fix_age_s",
        "location_provider",
    )
}
