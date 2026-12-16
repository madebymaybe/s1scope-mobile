package com.s1scope.mobile.data

/**
 * Resolves the battery state-of-health percentage reported by the BMS.
 *
 * Some BMS models do not implement SOH at all. They answer with a sentinel
 * (typically `0`) or alternate between a default (`100`) and that sentinel,
 * which used to make the UI flap between "100 %" and "0 %". A value is only
 * used when it is a real percentage and every source that reports one agrees;
 * otherwise the reading is "not reported" and the UI shows a dash.
 *
 * [resolve] is the stateless one-poll resolution. [BatteryHealthResolver]
 * layers the presentation hysteresis on top of it (see there).
 */
object BatteryHealth {
    /** Health is a percentage; 0 is the usual "SOH not available" sentinel. */
    const val MIN_VALID_PERCENT: Double = 1.0
    const val MAX_VALID_PERCENT: Double = 100.0

    /** Two sources within this many points describe the same reading. */
    const val AGREEMENT_TOLERANCE: Double = 1.0

    /**
     * @param percent the value to show, or null when the BMS did not report a
     *   usable health value. For a reading produced by [BatteryHealthResolver]
     *   this is the *presented* value, which may be a held last-valid value
     *   (see [held]).
     * @param rawValues `source=value` pairs exactly as received, for the debug
     *   log. They are numbers from the BMS, never secrets.
     * @param reason short explanation for the log.
     * @param held true when [percent] is a previously valid reading being
     *   held against a currently invalid/absent raw reading.
     * @param directPercent what the stateless [resolve] produced for this
     *   poll before any holding; null for readings from [resolve] itself is
     *   reported as the same value as [percent] by the resolver, while direct
     *   callers of [resolve] leave it null (meaning "[percent] is direct").
     */
    data class Reading(
        val percent: Double?,
        val rawValues: List<String>,
        val reason: String,
        val held: Boolean = false,
        val directPercent: Double? = null,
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

/**
 * Stateful battery-health resolution with flicker hysteresis.
 *
 * Field evidence (2026-12-16 logs): the raw health alternated
 * `battery_health_percent=100 -> ok` and `=0 -> not reported` on consecutive
 * ~2s polls, so the home screen flipped between "100.0 %" and "Not reported"
 * every poll. Health (SOH) changes slowly, so a single invalid/absent poll
 * is far more likely to be the sentinel flicker than a genuine change.
 *
 * Policy:
 * - A direct valid reading (`ok`) is presented immediately and remembered
 *   with its timestamp, refreshing the hold window.
 * - A direct invalid/absent reading (`invalid`/`absent`) presents the last
 *   valid value while it is at most [holdDurationMs] old (default 60s, i.e.
 *   roughly thirty 2s polls of sustained invalid readings). Once the held
 *   value is older than that, the reading falls back to "not reported" —
 *   the original `invalid`/`absent` reason is preserved in that case.
 * - Genuinely disagreeing *valid* sources (`sources disagree`) are not
 *   held: they present unknown immediately and clear the remembered value,
 *   so a later invalid poll cannot resurrect a pre-disagreement value.
 *   Disagreement is positive evidence the sources cannot be trusted to
 *   agree this poll, unlike a missing/sentinel value.
 *
 * The raw values and the direct (unheld) result are carried on every
 * [BatteryHealth.Reading] so poll logging stays exactly as diagnostic as
 * before. All methods are synchronized: the poll loop and connect probes
 * may resolve from different threads, and one shared instance (owned by
 * the process-wide [com.s1scope.mobile.service.RideSessionController]) is
 * used by both, so a held value survives across them.
 *
 * @param clock wall-clock source, injectable so hysteresis windows are
 *   unit-testable without sleeping.
 */
class BatteryHealthResolver(
    private val holdDurationMs: Long = DEFAULT_HOLD_DURATION_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var lastValidPercent: Double? = null
    private var lastValidAtMillis: Long = 0L

    /** Resolve [candidates] (raw named values) with hysteresis applied. */
    @Synchronized
    fun resolve(candidates: List<Pair<String, Any?>>): BatteryHealth.Reading =
        apply(BatteryHealth.resolve(candidates))

    /** Apply hysteresis to an already-resolved direct [reading]. */
    @Synchronized
    fun apply(reading: BatteryHealth.Reading): BatteryHealth.Reading {
        // Re-applying an already-held reading must not refresh its window.
        if (reading.held) return reading
        val now = clock()
        val direct = reading.directPercent ?: reading.percent
        return if (direct != null) {
            lastValidPercent = direct
            lastValidAtMillis = now
            reading.copy(held = false, directPercent = direct)
        } else if (reading.reason == REASON_SOURCES_DISAGREE) {
            lastValidPercent = null
            reading.copy(held = false, directPercent = null)
        } else {
            val held = lastValidPercent
            val ageMs = if (held == null) Long.MAX_VALUE else (now - lastValidAtMillis).coerceAtLeast(0L)
            if (held != null && ageMs <= holdDurationMs) {
                reading.copy(
                    percent = held,
                    reason = "held last valid (${reading.reason} raw, ${ageMs}ms old)",
                    held = true,
                    directPercent = null,
                )
            } else {
                if (ageMs > holdDurationMs) lastValidPercent = null
                reading.copy(percent = null, held = false, directPercent = null)
            }
        }
    }

    /** Forgets the held value (disconnect / session change). */
    @Synchronized
    fun reset() {
        lastValidPercent = null
        lastValidAtMillis = 0L
    }

    companion object {
        /** How long a valid health reading is held against invalid polls. */
        const val DEFAULT_HOLD_DURATION_MS: Long = 60_000L

        const val REASON_SOURCES_DISAGREE: String = "sources disagree"
    }
}
