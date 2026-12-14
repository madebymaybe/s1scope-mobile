package com.s1scope.mobile.data

import java.sql.DriverManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Runs the crash-recovery query against a real SQLite database (sqlite-jdbc)
 * so the open-ride detection is tested without an Android runtime.
 */
class RideOpenRecoverySqlTest {

    private data class Row(
        val id: Long,
        val host: String,
        val startedAt: Long,
        val lastActivityAt: Long,
        val lastSpeedKmh: Double?,
        val lastOdometerKm: Double?,
    )

    private fun openRides(): List<Row> =
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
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
                        odometer_km REAL
                    )
                    """.trimIndent(),
                )
                // Open ride 1 with two samples.
                statement.execute("INSERT INTO rides (host, started_at) VALUES ('scooter-a', 1000)")
                statement.execute(
                    "INSERT INTO ride_samples (ride_id, recorded_at, speed_kmh, odometer_km) " +
                        "VALUES (1, 1200, 0.0, 10.0)",
                )
                statement.execute(
                    "INSERT INTO ride_samples (ride_id, recorded_at, speed_kmh, odometer_km) " +
                        "VALUES (1, 3200, 4.0, 10.02)",
                )
                // Closed ride 2: must not be returned.
                statement.execute(
                    "INSERT INTO rides (host, started_at, ended_at, end_reason) " +
                        "VALUES ('scooter-a', 500, 900, 'disconnected')",
                )
                // Open ride 3 without samples: last activity falls back to its start.
                statement.execute("INSERT INTO rides (host, started_at) VALUES ('scooter-b', 5000)")
            }
            db.prepareStatement(RideQueries.OPEN_RIDES).use { query ->
                query.executeQuery().use { result ->
                    buildList {
                        while (result.next()) {
                            add(
                                Row(
                                    id = result.getLong("id"),
                                    host = result.getString("host"),
                                    startedAt = result.getLong("started_at"),
                                    lastActivityAt = result.getLong("last_activity"),
                                    lastSpeedKmh = result.getObject("last_speed") as Double?,
                                    lastOdometerKm = result.getObject("last_odometer") as Double?,
                                ),
                            )
                        }
                    }
                }
            }
        }

    @Test
    fun `only unclosed rides are recovered, with their newest sample`() {
        val rows = openRides()

        assertEquals(listOf(1L, 3L), rows.map { it.id })
        assertEquals(3_200, rows[0].lastActivityAt)
        assertEquals(4.0, rows[0].lastSpeedKmh)
        assertEquals(10.02, rows[0].lastOdometerKm)
    }

    @Test
    fun `an open ride without samples uses its start time`() {
        val empty = openRides().single { it.id == 3L }

        assertEquals(5_000, empty.lastActivityAt)
        assertNull(empty.lastSpeedKmh)
        assertNull(empty.lastOdometerKm)
    }
}
