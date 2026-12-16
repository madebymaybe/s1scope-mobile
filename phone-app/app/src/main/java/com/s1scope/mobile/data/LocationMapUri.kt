package com.s1scope.mobile.data

import java.util.Locale

/**
 * Pure construction of external-map links for a scooter-reported fix.
 *
 * Coordinates are displayed and linked exactly as the scooter reports them:
 * no platform coordinate offset correction is applied in this slice. This
 * file only builds the external links (no map SDK); the in-app osmdroid map
 * (ui/LiveLocationMapHelpers.kt) reuses [hasFix]/[formatCoordinate] from
 * here so both always agree. The geo URI targets whatever maps app the
 * phone has; the OpenStreetMap URI is the fallback when no app handles
 * `geo:`. Kept free of Android types so it can be unit tested on the JVM.
 */
object ScooterLocationUri {

    /** True when both coordinates are present, finite and in range. */
    fun hasFix(latitude: Double?, longitude: Double?): Boolean =
        latitude != null && longitude != null &&
            latitude.isFinite() && longitude.isFinite() &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0

    /** Six-decimal, locale-independent coordinate rendering (for display and URIs). */
    fun formatCoordinate(value: Double): String = String.format(Locale.US, "%.6f", value)

    /**
     * `geo:0,0?q=<lat>,<lon>(S1Scope%20Scooter)`, or null without a usable fix.
     * Coordinates are rounded to six decimals to match the on-screen display.
     */
    fun geoUri(latitude: Double?, longitude: Double?): String? {
        if (!hasFix(latitude, longitude)) return null
        val lat = formatCoordinate(latitude!!)
        val lon = formatCoordinate(longitude!!)
        return "geo:0,0?q=$lat,$lon(S1Scope%20Scooter)"
    }

    /**
     * `https://www.openstreetmap.org/?mlat=<lat>&mlon=<lon>#map=18/<lat>/<lon>`,
     * or null without a usable fix.
     */
    fun openStreetMapUri(latitude: Double?, longitude: Double?): String? {
        if (!hasFix(latitude, longitude)) return null
        val lat = formatCoordinate(latitude!!)
        val lon = formatCoordinate(longitude!!)
        return "https://www.openstreetmap.org/?mlat=$lat&mlon=$lon#map=18/$lat/$lon"
    }
}
