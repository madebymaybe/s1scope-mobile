package com.s1scope.mobile.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Types

/**
 * Runs the relay-ledger v4 migration ([SyncSchema.MIGRATION_V4_ADD_ODOMETER_KM])
 * against a database in the real pre-v4 shape: existing synced rows must stay
 * readable (with a NULL odometer) and new rows must carry the odometer.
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
                ps.setBytes(10, byteArrayOf(5, 6))
                ps.setLong(11, 0)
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
                    ps.setBytes(10, byteArrayOf(7, 8))
                    ps.setLong(11, 0)
                    return ps.executeUpdate()
                }
                assertEquals("duplicate is ignored, not an error", 0, insert())
            }
        }
    }
}
