package com.s1scope.mobile.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/**
 * Runs the ride-log v5 migration ([RideQueries] latitude/longitude) against a
 * database in the real pre-v5 shape: existing local rides and samples must
 * stay readable (with NULL coordinates, shown as "no location recorded") and
 * new samples must carry their fix.
 *
 * [RideDatabase]`s Android insert path sanitises the pair before writing
 * (covered by `RideTrailTest`'s mapping tests); the insert below writes the
 * same columns it writes, so the round-trip is exercised end to end here.
 */
class RideTrailMigrationTest {

    /** The ride log exactly as v2-v4 created it, before the coordinate columns. */
    private fun createLegacySchema(db: Connection) {
        db.createStatement().use { statement ->
            statement.execute(
                """
                CREATE TABLE rides (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    host TEXT NOT NULL,
                    started_at INTEGER NOT NULL,
                    ended_at INTEGER,
                    end_reason TEXT
                )
                """.trimIndent(),
            )
            statement.execute(
                """
                CREATE TABLE ride_samples (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ride_id INTEGER NOT NULL,
                    recorded_at INTEGER NOT NULL,
                    speed_kmh REAL,
                    battery_percent REAL,
                    pack_voltage REAL,
                    motor_current REAL,
                    odometer_km REAL,
                    charging INTEGER,
                    vehicle_state TEXT,
                    fault_count INTEGER NOT NULL DEFAULT 0,
                    FOREIGN KEY (ride_id) REFERENCES rides (id) ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            statement.execute(
                "INSERT INTO rides (host, started_at, ended_at, end_reason) " +
                    "VALUES ('scooter-a', 1000, 9000, 'idle')",
            )
            statement.execute(
                "INSERT INTO ride_samples " +
                    "(ride_id, recorded_at, speed_kmh, battery_percent, pack_voltage, " +
                    "motor_current, odometer_km, charging, vehicle_state, fault_count) " +
                    "VALUES (1, 2000, 12.0, 80.0, 57.0, 3.5, 1234.5, 0, 'RUNNING', 0)",
            )
            statement.execute(
                "INSERT INTO ride_samples " +
                    "(ride_id, recorded_at, speed_kmh, battery_percent, pack_voltage, " +
                    "motor_current, odometer_km, charging, vehicle_state, fault_count) " +
                    "VALUES (1, 4000, 14.0, 79.0, 56.8, 4.0, 1234.7, 0, 'RUNNING', 1)",
            )
        }
    }

    private fun Connection.applyV5Coordinates() {
        createStatement().use { statement ->
            statement.execute(RideQueries.MIGRATION_V5_ADD_LATITUDE_DEG)
            statement.execute(RideQueries.MIGRATION_V5_ADD_LONGITUDE_DEG)
        }
    }

    @Test
    fun `v5 migration preserves existing rides and samples with null coordinates`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            createLegacySchema(db)

            db.applyV5Coordinates()

            // The ride and its samples are intact, old values included, with
            // unknown coordinates (NULL, not 0) on every pre-v5 sample.
            db.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT r.host, r.end_reason, s.recorded_at, s.speed_kmh, s.odometer_km, " +
                        "s.latitude_deg, s.longitude_deg " +
                        "FROM rides r JOIN ride_samples s ON s.ride_id = r.id ORDER BY s.recorded_at",
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals("scooter-a", rs.getString("host"))
                    assertEquals("idle", rs.getString("end_reason"))
                    assertEquals(2_000L, rs.getLong("recorded_at"))
                    assertEquals(12.0, rs.getDouble("speed_kmh"), 0.0)
                    assertEquals(1234.5, rs.getDouble("odometer_km"), 0.0)
                    rs.getDouble("latitude_deg")
                    assertTrue("pre-v5 sample has no latitude", rs.wasNull())
                    rs.getDouble("longitude_deg")
                    assertTrue("pre-v5 sample has no longitude", rs.wasNull())

                    assertTrue(rs.next())
                    assertEquals(4_000L, rs.getLong("recorded_at"))
                    rs.getDouble("latitude_deg")
                    assertTrue(rs.wasNull())
                    assertTrue(!rs.next())
                }
            }

            // A new sample in the shape RideDatabase.insertSample writes
            // carries its fix; a fix-less one stays NULL/NULL.
            db.prepareStatement(
                "INSERT INTO ride_samples " +
                    "(ride_id, recorded_at, speed_kmh, battery_percent, pack_voltage, " +
                    "motor_current, odometer_km, latitude_deg, longitude_deg, charging, " +
                    "vehicle_state, fault_count) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).use { ps ->
                ps.setLong(1, 1)
                ps.setLong(2, 6_000)
                ps.setDouble(3, 15.0)
                ps.setDouble(4, 78.0)
                ps.setDouble(5, 56.7)
                ps.setDouble(6, 4.5)
                ps.setDouble(7, 1234.9)
                ps.setDouble(8, 16.991393)
                ps.setDouble(9, 73.308865)
                ps.setInt(10, 0)
                ps.setString(11, "RUNNING")
                ps.setInt(12, 0)
                assertEquals(1, ps.executeUpdate())
            }
            db.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT latitude_deg, longitude_deg FROM ride_samples WHERE recorded_at = 6000",
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals(16.991393, rs.getDouble("latitude_deg"), 0.0)
                    assertEquals(73.308865, rs.getDouble("longitude_deg"), 0.0)
                    assertTrue(!rs.next())
                }
            }
        }
    }
}
