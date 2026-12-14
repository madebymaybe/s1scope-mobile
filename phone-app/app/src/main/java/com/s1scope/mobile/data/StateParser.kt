package com.s1scope.mobile.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Raised when the scooter returns a body that is not valid state JSON. */
class StateParseException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * Parses the read-only `/api/v1/state` payload.
 *
 * The payload is a flat object plus a few nested maps. Unknown keys are
 * ignored on purpose so that a newer scooter firmware cannot break the app.
 */
object StateParser {

    fun parse(json: String): ScooterState {
        val obj = try {
            JSONObject(json)
        } catch (error: JSONException) {
            throw StateParseException("State response is not valid JSON", error)
        }
        return ScooterState(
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
            batteryHealthPercent = obj.doubleOrNull("battery_health_percent"),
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
        )
    }

    private fun JSONObject.present(key: String): Boolean = has(key) && !isNull(key)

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
}
