package com.s1scope.mobile.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Types

/**
 * Runs the relay-ledger v4 migration ([SyncSchema.MIGRATION_V4_ADD_ODOMETER_KM])
 * and the v5 coordinate migrations against databases in the real pre-v4/v4
 * shapes: existing synced rows must stay readable (with NULL odometer /
 * coordinates) and new rows must carry the new columns.
 */
class SyncLedgerMigrationTest {

    /** The ledger exactly as v2/v3 created it, before the odometer column. */
    private fun createLegacySchema(db: Connection) {
        db.createStatement().use { statement ->
            statement.execute(
                """
                CREATE TABLE synced_records (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    scooter_id TEXT NOT NULL,
                    sequence INTEGER NOT NULL,
                    kind INTEGER NOT NULL,
                    monotonic_ns INTEGER NOT NULL,
                    wall_ms INTEGER NOT NULL,
                    speed_kmh REAL,
                    battery_percent REAL,
                    pack_voltage REAL,
                    payload BLOB NOT NULL,
                    received_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            statement.execute(
                "CREATE UNIQUE INDEX synced_records_scooter_sequence " +
                    "ON synced_records (scooter_id, sequence)",
            )
            statement.execute(
                "INSERT INTO synced_records " +
                    "(scooter_id, sequence, kind, monotonic_ns, wall_ms, " +
                    "speed_kmh, battery_percent, pack_voltage, payload, received_at) " +
                    "VALUES ('aabb', 1, 1, 5, 1700000000000, 10.0, 80.0, 57.0, x'0102', 0)",
            )
            statement.execute(
                "INSERT INTO synced_records " +
                    "(scooter_id, sequence, kind, monotonic_ns, wall_ms, " +
                    "speed_kmh, battery_percent, pack_voltage, payload, received_at) " +
                    "VALUES ('aabb', 2, 1, 6, 1700000002000, 11.0, 79.5, 56.9, x'0304', 0)",
            )
        }
    }

    /** Applies the v5 coordinate columns, as an upgrade from v4/v3 does. */
    private fun Connection.applyV5Coordinates() {
        createStatement().use { statement ->
            statement.execute(SyncSchema.MIGRATION_V5_ADD_LATITUDE_DEG)
            statement.execute(SyncSchema.MIGRATION_V5_ADD_LONGITUDE_DEG)
        }
    }

    /** Applies the v6 estimator columns, as an upgrade from v5..v2 does. */
    private fun Connection.applyV6EstimatorColumns() {
        createStatement().use { statement ->
            statement.execute(SyncSchema.MIGRATION_V6_ADD_BATTERY_CURRENT_A)
            statement.execute(SyncSchema.MIGRATION_V6_ADD_CHARGING_CURRENT_A)
            statement.execute(SyncSchema.MIGRATION_V6_ADD_CHARGING_VOLTAGE_V)
            statement.execute(SyncSchema.MIGRATION_V6_ADD_PACK_TEMPERATURE_C)
        }
    }

    @Test
    fun `v4 migration preserves existing synced rows and adds the odometer column`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            createLegacySchema(db)

            db.createStatement().use { it.execute(SyncSchema.MIGRATION_V4_ADD_ODOMETER_KM) }

            // Existing rows are still there, with their old values intact and
            // an unknown odometer (NULL, not 0).
            db.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT sequence, wall_ms, speed_kmh, battery_percent, pack_voltage, " +
                        "odometer_km FROM synced_records ORDER BY sequence",
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1L, rs.getLong("sequence"))
                    assertEquals(1_700_000_000_000L, rs.getLong("wall_ms"))
                    assertEquals(10.0, rs.getDouble("speed_kmh"), 0.0)
                    assertEquals(80.0, rs.getDouble("battery_percent"), 0.0)
                    assertEquals(57.0, rs.getDouble("pack_voltage"), 0.0)
                    rs.getDouble("odometer_km")
                    assertTrue(rs.wasNull())

                    assertTrue(rs.next())
                    assertEquals(2L, rs.getLong("sequence"))
                    rs.getDouble("odometer_km")
                    assertTrue(rs.wasNull())
                    assertTrue(!rs.next())
                }
            }

            // Continuing the upgrade to the current schema (v6), so the
            // production insert/page SQL below can run as written.
            db.applyV5Coordinates()
            db.applyV6EstimatorColumns()

            // A new record written through the production insert carries it.
            db.prepareStatement(SyncSchema.SQL_INSERT_RECORD).use { ps ->
                ps.setString(1, "aabb")
                ps.setLong(2, 3)
                ps.setInt(3, 1)
                ps.setLong(4, 7)
                ps.setLong(5, 1_700_000_004_000L)
                ps.setDouble(6, 12.0)
                ps.setDouble(7, 79.0)
                ps.setDouble(8, 56.8)
                ps.setDouble(9, 1234.75)
                ps.setNull(10, Types.REAL)
                ps.setNull(11, Types.REAL)
                ps.setNull(12, Types.REAL)
                ps.setNull(13, Types.REAL)
                ps.setNull(14, Types.REAL)
                ps.setNull(15, Types.REAL)
                ps.setBytes(16, byteArrayOf(5, 6))
                ps.setLong(17, 0)
                assertEquals(1, ps.executeUpdate())
            }
            db.prepareStatement(SyncSchema.SQL_SELECT_SYNCED_RECORDS_PAGE).use { ps ->
                ps.setString(1, "aabb")
                ps.setLong(2, Long.MIN_VALUE)
                ps.setInt(3, 10)
                ps.executeQuery().use { rs ->
                    val odometers = buildList {
                        while (rs.next()) {
                            val odometer = rs.getDouble(6)
                            add(if (rs.wasNull()) null else odometer)
                        }
                    }
                    assertEquals(listOf(null, null, 1234.75), odometers)
                }
            }
        }
    }

    @Test
    fun `the unique dedupe index survives the migration`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            createLegacySchema(db)
            db.createStatement().use { it.execute(SyncSchema.MIGRATION_V4_ADD_ODOMETER_KM) }
            db.applyV5Coordinates()
            db.applyV6EstimatorColumns()

            db.prepareStatement(SyncSchema.SQL_INSERT_RECORD).use { ps ->
                fun insert(): Int {
                    ps.setString(1, "aabb")
                    ps.setLong(2, 1) // already stored before the migration
                    ps.setInt(3, 1)
                    ps.setLong(4, 8)
                    ps.setLong(5, 1_700_000_006_000L)
                    ps.setNull(6, Types.REAL)
                    ps.setNull(7, Types.REAL)
                    ps.setNull(8, Types.REAL)
                    ps.setNull(9, Types.REAL)
                    ps.setNull(10, Types.REAL)
                    ps.setNull(11, Types.REAL)
                    ps.setNull(12, Types.REAL)
                    ps.setNull(13, Types.REAL)
                    ps.setNull(14, Types.REAL)
                    ps.setNull(15, Types.REAL)
                    ps.setBytes(16, byteArrayOf(7, 8))
                    ps.setLong(17, 0)
                    return ps.executeUpdate()
                }
                assertEquals("duplicate is ignored, not an error", 0, insert())
            }
        }
    }

    @Test
    fun `v5 migration preserves v4 rows with null coordinates and stores new fixes`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            // A v4 ledger: the legacy rows plus the odometer column, one of
            // them carrying a real odometer reading.
            createLegacySchema(db)
            db.createStatement().use { statement ->
                statement.execute(SyncSchema.MIGRATION_V4_ADD_ODOMETER_KM)
                statement.execute("UPDATE synced_records SET odometer_km = 1234.5 WHERE sequence = 1")
            }

            db.applyV5Coordinates()

            // Existing rows are intact, odometer included, coordinates NULL.
            db.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT sequence, speed_kmh, odometer_km, latitude_deg, longitude_deg " +
                        "FROM synced_records ORDER BY sequence",
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1L, rs.getLong("sequence"))
                    assertEquals(10.0, rs.getDouble("speed_kmh"), 0.0)
                    assertEquals(1234.5, rs.getDouble("odometer_km"), 0.0)
                    rs.getDouble("latitude_deg")
                    assertTrue("pre-v5 row has no latitude", rs.wasNull())
                    rs.getDouble("longitude_deg")
                    assertTrue("pre-v5 row has no longitude", rs.wasNull())

                    assertTrue(rs.next())
                    assertEquals(2L, rs.getLong("sequence"))
                    rs.getDouble("latitude_deg")
                    assertTrue(rs.wasNull())
                    assertTrue(!rs.next())
                }
            }

            // Bring the ledger to the current schema so the production
            // insert/page SQL below can run as written.
            db.applyV6EstimatorColumns()

            // A new record written through the production insert carries its fix.
            db.prepareStatement(SyncSchema.SQL_INSERT_RECORD).use { ps ->
                ps.setString(1, "aabb")
                ps.setLong(2, 3)
                ps.setInt(3, 1)
                ps.setLong(4, 7)
                ps.setLong(5, 1_700_000_004_000L)
                ps.setDouble(6, 12.0)
                ps.setDouble(7, 79.0)
                ps.setDouble(8, 56.8)
                ps.setDouble(9, 1234.75)
                ps.setDouble(10, 16.991393)
                ps.setDouble(11, 73.308865)
                ps.setNull(12, Types.REAL)
                ps.setNull(13, Types.REAL)
                ps.setNull(14, Types.REAL)
                ps.setNull(15, Types.REAL)
                ps.setBytes(16, byteArrayOf(5, 6))
                ps.setLong(17, 0)
                assertEquals(1, ps.executeUpdate())
            }
            db.prepareStatement(SyncSchema.SQL_SELECT_SYNCED_RECORDS_PAGE).use { ps ->
                ps.setString(1, "aabb")
                ps.setLong(2, Long.MIN_VALUE)
                ps.setInt(3, 10)
                ps.executeQuery().use { rs ->
                    val fixes = buildList {
                        while (rs.next()) {
                            val latitude = rs.getDouble(7)
                            val latitudeOrNull = if (rs.wasNull()) null else latitude
                            val longitude = rs.getDouble(8)
                            add(latitudeOrNull to if (rs.wasNull()) null else longitude)
                        }
                    }
                    assertEquals(
                        listOf(null to null, null to null, 16.991393 to 73.308865),
                        fixes,
                    )
                }
            }
        }
    }

    @Test
    fun `v6 migration preserves v5 rows with null estimator inputs and stores new ones`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            // A v5 ledger: legacy rows plus odometer and coordinate columns.
            createLegacySchema(db)
            db.createStatement().use { statement ->
                statement.execute(SyncSchema.MIGRATION_V4_ADD_ODOMETER_KM)
            }
            db.applyV5Coordinates()

            db.applyV6EstimatorColumns()
            db.createStatement().use { statement ->
                for (sql in SyncSchema.CREATE_BATTERY_HEALTH_TABLES) statement.execute(sql)
            }

            // Existing rows are intact, estimator inputs NULL (unknown, not 0).
            db.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT sequence, battery_percent, battery_current_a, " +
                        "charging_current_a, charging_voltage_v, pack_temperature_c " +
                        "FROM synced_records ORDER BY sequence",
                ).use { rs ->
                    assertTrue(rs.next())
                    assertEquals(1L, rs.getLong("sequence"))
                    assertEquals(80.0, rs.getDouble("battery_percent"), 0.0)
                    for (column in listOf(
                        "battery_current_a", "charging_current_a",
                        "charging_voltage_v", "pack_temperature_c",
                    )) {
                        rs.getDouble(column)
                        assertTrue("pre-v6 row has no $column", rs.wasNull())
                    }
                    assertTrue(rs.next())
                    assertEquals(2L, rs.getLong("sequence"))
                    assertTrue(!rs.next())
                }
            }

            // A new record written through the production insert carries its
            // estimator inputs, and the page query returns them (columns 9-12).
            db.prepareStatement(SyncSchema.SQL_INSERT_RECORD).use { ps ->
                ps.setString(1, "aabb")
                ps.setLong(2, 3)
                ps.setInt(3, 1)
                ps.setLong(4, 7)
                ps.setLong(5, 1_700_000_004_000L)
                ps.setNull(6, Types.REAL)
                ps.setDouble(7, 81.0)
                ps.setDouble(8, 57.1)
                ps.setNull(9, Types.REAL)
                ps.setNull(10, Types.REAL)
                ps.setNull(11, Types.REAL)
                ps.setDouble(12, 5.25) // battery_current_a, + while charging
                ps.setDouble(13, 5.0) // charging_current_a
                ps.setDouble(14, 58.4) // charging_voltage_v
                ps.setDouble(15, 29.5) // pack_temperature_c
                ps.setBytes(16, byteArrayOf(5, 6))
                ps.setLong(17, 0)
                assertEquals(1, ps.executeUpdate())
            }
            db.prepareStatement(SyncSchema.SQL_SELECT_SYNCED_RECORDS_PAGE).use { ps ->
                ps.setString(1, "aabb")
                ps.setLong(2, Long.MIN_VALUE)
                ps.setInt(3, 10)
                ps.executeQuery().use { rs ->
                    var lastInputs: List<Double?> = emptyList()
                    while (rs.next()) {
                        lastInputs = listOf(9, 10, 11, 12).map { column ->
                            val value = rs.getDouble(column)
                            if (rs.wasNull()) null else value
                        }
                    }
                    assertEquals(listOf(5.25, 5.0, 58.4, 29.5), lastInputs)
                }
            }
        }
    }
}
