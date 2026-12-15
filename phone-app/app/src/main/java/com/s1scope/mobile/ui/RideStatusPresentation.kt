package com.s1scope.mobile.ui

import java.util.Locale

/**
 * Compact local-ride status shown on the telemetry (home) screen.
 *
 * There is deliberately no idle presentation: when no local ride is being
 * recorded the home screen shows no ride-recording card at all. Rides the
 * scooter recorded while the phone was away/offline arrive through the
 * scooter cache and the local/relay sync history instead, so the phone no
 * longer needs a persistent "background recording" explanation.
 */
data class RideStatusPresentation(
    val title: String,
    /** e.g. "42 samples · 1.23 km". */
    val detail: String,
    val sampleCount: Int,
    val distanceKm: Double,
)

/**
 * Presentation for the active local ride, or `null` when idle (no card).
 * Pure so the idle/active mapping is unit-testable without Compose.
 */
fun rideStatusPresentation(
    rideActive: Boolean,
    sampleCount: Int,
    distanceKm: Double,
): RideStatusPresentation? {
    if (!rideActive) return null
    return RideStatusPresentation(
        title = "Recording ride",
        detail = "%d samples · %.2f km".format(Locale.US, sampleCount, distanceKm),
        sampleCount = sampleCount,
        distanceKm = distanceKm,
    )
}
