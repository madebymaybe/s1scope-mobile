package com.s1scope.mobile.data

import java.math.BigDecimal

/**
 * Outcome of parsing the manual pack-capacity field.
 *
 * The scooter does not report a pack capacity (there is no capacity/energy
 * field in the telemetry), so the value is entirely user supplied. This type
 * is the single place that decides what an entry means, shared by the
 * ViewModel, the UI and the JVM tests.
 */
sealed interface PackCapacityResult {
    /** The field was empty: the capacity is cleared and only %/km is shown. */
    data object Cleared : PackCapacityResult

    /** A positive capacity, with the normalised text to show in the field. */
    data class Saved(val wh: Double, val display: String) : PackCapacityResult

    /** Not a positive finite number; [message] is shown inline. */
    data class Invalid(val message: String) : PackCapacityResult
}

/**
 * Pure parsing/normalisation of the pack capacity.
 *
 * TODO: a per-model default capacity table would remove this manual entry,
 * but the scooter reports no capacity at all, so it stays user-supplied until
 * such a table exists.
 */
object PackCapacityRules {
    const val INVALID_MESSAGE = "Enter a positive capacity in Wh, or leave it empty."

    /** Accepts a dot or a comma as the decimal separator, like the input filter. */
    fun parse(raw: String): PackCapacityResult {
        val text = raw.trim().replace(',', '.')
        if (text.isEmpty()) return PackCapacityResult.Cleared
        val parsed = text.toDoubleOrNull()
        if (parsed == null || !parsed.isFinite() || parsed <= 0.0) {
            return PackCapacityResult.Invalid(INVALID_MESSAGE)
        }
        return PackCapacityResult.Saved(parsed, format(parsed))
    }

    /** Plain decimal, no exponent and no trailing zeros: 1170, 540.5, 0.1. */
    fun format(wh: Double): String =
        BigDecimal.valueOf(wh).stripTrailingZeros().toPlainString()
}
