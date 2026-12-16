package com.s1scope.mobile.data

/**
 * Pure ride-trail extraction shared by local rides ([RideSample]) and synced
 * rides (`SyncedSample` in `data/sync/SyncedRideHistory.kt`), so the JVM tests
 * can exercise the whole rule without Android or osmdroid types. The osmdroid
 * drawing lives in `ui/RideTrailMapView.kt`.
 *
 * Coordinates are validated as a *pair*: both must be present, finite and in
 * range (latitude `[-90, 90]`, longitude `[-180, 180]`), and the pair `(0, 0)`
 * is treated as "no fix" (the reporting platform's unset default) rather than
 * a real position in the Gulf of Guinea. This is deliberately stricter than
 * [ScooterLocationUri.hasFix], which the live-location display uses and which
 * still accepts `(0, 0)`; nothing already stored or already displayed as a
 * live fix changes, but `(0, 0)` is never persisted as a trail point and never
 * drawn as one. A pair that fails any part of the rule sanitises to two nulls:
 * a valid latitude with a missing/invalid longitude is not half a position.
 *
 * Extraction is deliberately minimal — there is **no smoothing, no spike or
 * jump filtering and no down-sampling**. Samples are taken in recorded order,
 * invalid/no-fix points are dropped, and consecutive duplicates (exact
 * equality) are dropped; a point repeated later after moving away is kept, so
 * a loop back to the start still closes. The consequence is documented rather
 * than hidden: a single GPS glitch that jumps far away and back will be drawn
 * as a spike in the polyline, because the reported points are drawn as
 * reported. Filtering such spikes needs a speed/accuracy rule the current
 * slice does not have (stored samples carry no accuracy), and inventing one
 * here would silently erase real travel.
 */
data class TrailPoint(
    val latitude: Double,
    val longitude: Double,
)

/**
 * Latitude/longitude extremes of a trail, for fitting the map camera to the
 * whole ride instead of its last point. Longitudes are plain min/max: a trail
 * crossing the antimeridian (`-180`/`180`) would span almost the whole world
 * and fit very loosely. That case is accepted for this slice (the scooters
 * report in one region); no dateline unwrapping is attempted.
 */
data class TrailBounds(
    val minLatitude: Double,
    val maxLatitude: Double,
    val minLongitude: Double,
    val maxLongitude: Double,
) {
    val centerLatitude: Double get() = (minLatitude + maxLatitude) / 2.0
    val centerLongitude: Double get() = (minLongitude + maxLongitude) / 2.0

    /**
     * This box grown around its centre by [scale] (and to at least
     * [minSpanDegrees] on each axis, so a very short trail does not zoom to
     * the map maximum), clamped back into the valid coordinate ranges.
     */
    fun expanded(scale: Double = DEFAULT_SCALE, minSpanDegrees: Double = DEFAULT_MIN_SPAN_DEGREES): TrailBounds {
        fun axis(min: Double, max: Double, lo: Double, hi: Double): Pair<Double, Double> {
            val center = (min + max) / 2.0
            val span = maxOf((max - min) * scale, minSpanDegrees)
            return (center - span / 2.0).coerceIn(lo, hi) to (center + span / 2.0).coerceIn(lo, hi)
        }
        val (latMin, latMax) = axis(minLatitude, maxLatitude, -90.0, 90.0)
        val (lonMin, lonMax) = axis(minLongitude, maxLongitude, -180.0, 180.0)
        return TrailBounds(latMin, latMax, lonMin, lonMax)
    }

    companion object {
        const val DEFAULT_SCALE: Double = 1.25
        const val DEFAULT_MIN_SPAN_DEGREES: Double = 0.01
    }
}

object RideTrail {

    /**
     * The point for a raw coordinate pair when it is a usable stored/trail
     * fix (see the file header), else null.
     */
    fun validPoint(latitude: Double?, longitude: Double?): TrailPoint? {
        if (latitude == null || longitude == null) return null
        if (!ScooterLocationUri.hasFix(latitude, longitude)) return null
        // (0, 0) is "no fix reported", not a position, for stored trails.
        // -0.0 == 0.0, so a signed zero pair is rejected here too.
        if (latitude == 0.0 && longitude == 0.0) return null
        return TrailPoint(latitude, longitude)
    }

    /**
     * The pair to persist for a raw coordinate pair: both values when
     * [validPoint] accepts them, two nulls otherwise. Nulls stay null.
     */
    fun sanitizedPair(latitude: Double?, longitude: Double?): Pair<Double?, Double?> {
        val point = validPoint(latitude, longitude) ?: return null to null
        return point.latitude to point.longitude
    }

    /**
     * Ordered valid trail points for raw coordinate pairs in recorded order:
     * invalid/no-fix pairs dropped, consecutive duplicates dropped, order
     * otherwise preserved. See the file header for the (absent) jump handling.
     */
    fun extractCoordinates(coordinates: Iterable<Pair<Double?, Double?>>): List<TrailPoint> {
        val points = mutableListOf<TrailPoint>()
        for ((latitude, longitude) in coordinates) {
            val point = validPoint(latitude, longitude) ?: continue
            if (points.lastOrNull() != point) points += point
        }
        return points
    }

    /** [extractCoordinates] over samples in their recorded order. */
    fun <T> extract(
        samples: Iterable<T>,
        latitude: (T) -> Double?,
        longitude: (T) -> Double?,
    ): List<TrailPoint> =
        extractCoordinates(samples.map { latitude(it) to longitude(it) })

    /** The trail of one local ride's samples, in recorded order. */
    fun fromRideSamples(samples: List<RideSample>): List<TrailPoint> =
        extract(samples, { it.latitudeDeg }, { it.longitudeDeg })

    /** Latitude/longitude extremes of [points], or null for an empty trail. */
    fun bounds(points: List<TrailPoint>): TrailBounds? {
        if (points.isEmpty()) return null
        var minLat = points[0].latitude
        var maxLat = points[0].latitude
        var minLon = points[0].longitude
        var maxLon = points[0].longitude
        for (point in points) {
            minLat = minOf(minLat, point.latitude)
            maxLat = maxOf(maxLat, point.latitude)
            minLon = minOf(minLon, point.longitude)
            maxLon = maxOf(maxLon, point.longitude)
        }
        return TrailBounds(minLat, maxLat, minLon, maxLon)
    }
}
