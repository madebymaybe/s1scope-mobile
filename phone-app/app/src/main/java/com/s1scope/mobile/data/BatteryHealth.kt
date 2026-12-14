package com.s1scope.mobile.data

/**
 * Resolves the battery state-of-health percentage reported by the BMS.
 *
 * Some BMS models do not implement SOH at all. They answer with a sentinel
 * (typically `0`) or alternate between a default (`100`) and that sentinel,
 * which used to make the UI flap between "100 %" and "0 %". A value is only
 * used when it is a real percentage and every source that reports one agrees;
 * otherwise the reading is "not reported" and the UI shows a dash.
 */
object BatteryHealth {
    /** Health is a percentage; 0 is the usual "SOH not available" sentinel. */
    const val MIN_VALID_PERCENT: Double = 1.0
    const val MAX_VALID_PERCENT: Double = 100.0

    /** Two sources within this many points describe the same reading. */
    const val AGREEMENT_TOLERANCE: Double = 1.0

    /**
     * @param percent the value to show, or null when the BMS did not report a
     *   usable health value.
     * @param rawValues `source=value` pairs exactly as received, for the debug
     *   log. They are numbers from the BMS, never secrets.
     * @param reason short explanation for the log.
     */
    data class Reading(
        val percent: Double?,
        val rawValues: List<String>,
        val reason: String,
    )

    /**
     * @param candidates named raw values; `null` means the field was absent.
     */
    fun resolve(candidates: List<Pair<String, Any?>>): Reading {
        val rawValues = candidates.map { (name, raw) -> "$name=${render(raw)}" }
        val present = candidates.filter { (_, raw) -> raw != null }
        if (present.isEmpty()) return Reading(null, rawValues, "absent")

        val parsed = present.mapNotNull { (name, raw) ->
            parse(raw)?.let { name to it }
        }
        if (parsed.isEmpty()) return Reading(null, rawValues, "invalid")

        val valid = parsed.filter { (_, value) ->
            value.isFinite() &&
                value >= MIN_VALID_PERCENT &&
                value <= MAX_VALID_PERCENT
        }
        if (valid.isEmpty()) return Reading(null, rawValues, "invalid")

        val lowest = valid.minOf { it.second }
        val highest = valid.maxOf { it.second }
        if (highest - lowest > AGREEMENT_TOLERANCE) {
            return Reading(null, rawValues, "sources disagree")
        }

        // All sources agree: prefer the dedicated field (first candidate) over
        // a derived per-source value.
        return Reading(valid.first().second, rawValues, "ok")
    }

    private fun parse(raw: Any?): Double? = when (raw) {
        null -> null
        is Number -> raw.toDouble()
        is String -> raw.trim().toDoubleOrNull()
        else -> null
    }

    private fun render(raw: Any?): String = when (raw) {
        null -> "<absent>"
        is String -> if (raw.isBlank()) "<blank>" else raw.take(24)
        else -> raw.toString().take(24)
    }
}
