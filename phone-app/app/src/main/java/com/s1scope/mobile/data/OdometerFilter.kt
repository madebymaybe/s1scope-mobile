package com.s1scope.mobile.data

/**
 * Collapses the alternating readings of one physical odometer that some
 * scooters publish from two CAN sources with different precision
 * (for example `15646.0` and `15646.944` on consecutive polls).
 *
 * The filter is a forward-only ratchet with a "same event" band:
 *
 * - a reading at or above the held value is real travel (or the same value
 *   from the more precise source) and replaces it;
 * - a reading below the held value is ignored while it stays inside the band,
 *   because it is the same odometer seen with less precision;
 * - a drop larger than the band is an odometer reset (or a different source),
 *   so the held value follows it.
 *
 * The result is monotonic within a band, so downstream distance maths never
 * sees the value jump back and forth, and forward travel is never delayed.
 */
class OdometerFilter(private val sameEventKm: Double = DEFAULT_SAME_EVENT_KM) {
    private var heldKm: Double? = null

    /** Returns the value to use downstream; null only when there is nothing to use. */
    fun filter(rawKm: Double?): Double? {
        if (rawKm == null || !rawKm.isFinite()) return null
        val held = heldKm
        if (held == null) {
            heldKm = rawKm
            return rawKm
        }
        if (rawKm >= held || held - rawKm > sameEventKm) {
            heldKm = rawKm
        }
        return heldKm
    }

    fun reset() {
        heldKm = null
    }

    companion object {
        /** Widest gap expected between two representations of the same odometer. */
        const val DEFAULT_SAME_EVENT_KM: Double = 1.0
    }
}
