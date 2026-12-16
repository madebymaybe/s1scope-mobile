package com.s1scope.mobile.data

/**
 * SQL shared by the ride log and its JVM tests.
 *
 * Kept outside [RideDatabase] so a plain sqlite-jdbc test can exercise the
 * crash-recovery query without an Android runtime.
 */
object RideQueries {

    /**
     * Ride-log v5: the scooter's reported fix at poll time, stored with each
     * local sample so a locally recorded ride can draw its trail. Existing
     * samples keep their data and read NULL here (no location for those
     * rides), exactly like the synced ledger's v5 columns.
     */
    const val MIGRATION_V5_ADD_LATITUDE_DEG =
        "ALTER TABLE ride_samples ADD COLUMN latitude_deg REAL"

    const val MIGRATION_V5_ADD_LONGITUDE_DEG =
        "ALTER TABLE ride_samples ADD COLUMN longitude_deg REAL"

    /**
     * Rides that were never closed, oldest first, with the newest sample's
     * values. A process death leaves these behind.
     */
    const val OPEN_RIDES = """
        SELECT r.id, r.host, r.started_at,
               COALESCE(MAX(s.recorded_at), r.started_at) AS last_activity,
               (SELECT s2.speed_kmh FROM ride_samples s2
                 WHERE s2.ride_id = r.id
                 ORDER BY s2.recorded_at DESC LIMIT 1) AS last_speed,
               (SELECT s2.odometer_km FROM ride_samples s2
                 WHERE s2.ride_id = r.id
                 ORDER BY s2.recorded_at DESC LIMIT 1) AS last_odometer
        FROM rides r
        LEFT JOIN ride_samples s ON s.ride_id = r.id
        WHERE r.ended_at IS NULL
        GROUP BY r.id
        ORDER BY r.started_at ASC
    """
}
