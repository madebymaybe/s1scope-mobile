package com.s1scope.mobile.ui

import com.s1scope.mobile.data.ScooterLocationUri
import com.s1scope.mobile.data.ScooterState
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure decisions behind the in-app live-location map (see
 * `LiveLocationMapView.kt` for the osmdroid `AndroidView` itself).
 *
 * Everything here is free of Android and osmdroid types so the marker /
 * camera / accuracy-circle rules can be unit tested on the JVM. The rules
 * exist to protect the panel from the ~2 s poll (or relay-live frame)
 * cadence: a new [ScooterState] arrives constantly, but the map must only
 * move its camera or redraw its marker when the reported fix actually
 * changed in a way a rider would notice.
 */

/** Height of the embedded map, inside the required 220–260 dp band. */
const val LIVE_MAP_HEIGHT_DP: Int = 240

/** Street-level zoom used for the first centring (and only there; see below). */
const val LIVE_MAP_DEFAULT_ZOOM: Double = 17.0

/**
 * How far the scooter must have moved from the point the camera was last
 * centred on before the camera follows it automatically. Below this, GPS
 * jitter and short creeps update only the marker, never the viewport, so
 * the user's own pan/zoom is not fought on every poll.
 */
const val LIVE_MAP_RECENTER_THRESHOLD_M: Double = 25.0

/**
 * A usable scooter fix, reduced to what the map draws. [accuracyM] is
 * already sanitised: null means "no trustworthy radius" (absent, zero,
 * negative or non-finite as reported), never a guess.
 */
data class LiveLocationFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyM: Double? = null,
)

/**
 * Memoisation key for marker/circle redraws: coordinates rounded to six
 * decimals (the same precision as the numeric rows and the external
 * `geo:` URI, ≈0.11 m) and accuracy rounded to tenths of a metre. Two
 * consecutive fixes with the same key draw identically, so the map view
 * skips the redraw entirely.
 */
data class RoundedLiveLocationFix(
    val latitudeMicroDegrees: Long,
    val longitudeMicroDegrees: Long,
    val accuracyTenthsOfMetre: Long?,
)

/**
 * The fix to draw for [state], or null when there is no valid fix yet
 * (missing, out-of-range or non-finite coordinates). Validity is exactly
 * [ScooterLocationUri.hasFix]'s, so the map, the numeric rows and the
 * external-maps action can never disagree about whether a fix exists.
 */
fun liveLocationFix(state: ScooterState): LiveLocationFix? {
    if (!ScooterLocationUri.hasFix(state.latitude, state.longitude)) return null
    return LiveLocationFix(
        latitude = state.latitude!!,
        longitude = state.longitude!!,
        accuracyM = sanitizedAccuracyM(state.locationAccuracyM),
    )
}

/** A reported accuracy radius worth drawing, or null when there is none. */
fun sanitizedAccuracyM(accuracyM: Double?): Double? =
    accuracyM?.takeIf { it.isFinite() && it > 0.0 }

/** Radius for the accuracy circle around [fix], or null to draw no circle. */
fun accuracyCircleRadiusM(fix: LiveLocationFix): Double? = sanitizedAccuracyM(fix.accuracyM)

/** [fix] rounded for memoised marker/circle updates; see [RoundedLiveLocationFix]. */
fun roundedLiveLocationKey(fix: LiveLocationFix): RoundedLiveLocationFix =
    RoundedLiveLocationFix(
        latitudeMicroDegrees = (fix.latitude * 1_000_000.0).roundToLong(),
        longitudeMicroDegrees = (fix.longitude * 1_000_000.0).roundToLong(),
        accuracyTenthsOfMetre = sanitizedAccuracyM(fix.accuracyM)
            ?.let { (it * 10.0).roundToLong() },
    )

/** True when two fixes round to the same marker/circle drawing. */
fun hasSameRoundedFix(first: LiveLocationFix, second: LiveLocationFix): Boolean =
    roundedLiveLocationKey(first) == roundedLiveLocationKey(second)

/**
 * Great-circle distance in metres between two coordinates (haversine).
 * Returns NaN for non-finite input so callers comparing against a
 * threshold fail safe (NaN comparisons are false — no spurious camera
 * move).
 */
fun distanceMeters(
    latitude1: Double,
    longitude1: Double,
    latitude2: Double,
    longitude2: Double,
): Double {
    val coords = doubleArrayOf(latitude1, longitude1, latitude2, longitude2)
    if (coords.any { !it.isFinite() }) return Double.NaN
    val phi1 = Math.toRadians(latitude1)
    val phi2 = Math.toRadians(latitude2)
    val deltaPhi = Math.toRadians(latitude2 - latitude1)
    val deltaLambda = Math.toRadians(longitude2 - longitude1)
    val sinHalfPhi = sin(deltaPhi / 2.0)
    val sinHalfLambda = sin(deltaLambda / 2.0)
    val haversine = sinHalfPhi * sinHalfPhi +
        cos(phi1) * cos(phi2) * sinHalfLambda * sinHalfLambda
    // Clamp: antipodal inputs can round the haversine a hair past 1.0.
    val clamped = haversine.coerceIn(0.0, 1.0)
    return EARTH_RADIUS_M * 2.0 * atan2(sqrt(clamped), sqrt(1.0 - clamped))
}

/** Distance in metres between two fixes (see [distanceMeters]). */
fun distanceMeters(first: LiveLocationFix, second: LiveLocationFix): Double =
    distanceMeters(first.latitude, first.longitude, second.latitude, second.longitude)

/**
 * Whether the camera should centre on [candidate].
 *
 * - No candidate (or an unusable one): never move.
 * - [forceRecenter] (the Recenter button): always move to a valid fix.
 * - Never centred yet: move (the first fix centres the map).
 * - Otherwise: move only when [candidate] is more than
 *   [LIVE_MAP_RECENTER_THRESHOLD_M] from [lastCenteredOn] — the last point
 *   the camera itself centred on, *not* the latest marker position. The
 *   marker may creep freely (sub-threshold fixes still redraw it); the
 *   accumulated drift is measured from the centred point, so a slow move
 *   eventually follows while stationary jitter never does.
 */
fun shouldRecenterCamera(
    lastCenteredOn: LiveLocationFix?,
    candidate: LiveLocationFix?,
    forceRecenter: Boolean = false,
): Boolean {
    if (candidate == null) return false
    if (!ScooterLocationUri.hasFix(candidate.latitude, candidate.longitude)) return false
    if (forceRecenter) return true
    if (lastCenteredOn == null) return true
    if (!ScooterLocationUri.hasFix(lastCenteredOn.latitude, lastCenteredOn.longitude)) return true
    return distanceMeters(lastCenteredOn, candidate) > LIVE_MAP_RECENTER_THRESHOLD_M
}

/** `"51.507400, -0.127800"` marker label: six-decimal, locale-independent. */
fun formatLiveLocation(fix: LiveLocationFix): String =
    ScooterLocationUri.formatCoordinate(fix.latitude) + ", " +
        ScooterLocationUri.formatCoordinate(fix.longitude)

private const val EARTH_RADIUS_M: Double = 6_371_000.0
