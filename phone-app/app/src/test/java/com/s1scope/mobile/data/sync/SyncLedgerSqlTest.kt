package com.s1scope.mobile.data.sync

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Types

/**
 * Runs the production SQL from [SyncSchema] against real SQLite (JDBC), so the
 * unique index, the ascending watermark query and the watermark upsert are
 * exercised exactly as the Android ledger uses them.
 */
class SyncLedgerSqlTest {

    private lateinit var db: Connection

    @Before
    fun open() {
        db = DriverManager.getConnection("jdbc:sqlite::memory:")
        db.createStatement().use { statement ->
            for (sql in SyncSchema.CREATE_TABLES) statement.execute(sql)
        }
    }

    @After
    fun close() {
        db.close()
    }

    private fun insertRecord(scooterHex: String, sequence: Long): Boolean =
        db.prepareStatement(SyncSchema.SQL_INSERT_RECORD).use { ps ->
            ps.setString(1, scooterHex)
            ps.setLong(2, sequence)
            ps.setInt(3, 1)
            ps.setLong(4, sequence)
            ps.setLong(5, sequence * 1000)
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
            ps.setBytes(16, byteArrayOf(1, 2))
            ps.setLong(17, 0)
            ps.executeUpdate() > 0
        }

    private fun insertSampleRecord(
        scooterHex: String,
        sequence: Long,
        wall: Long,
        speed: Double?,
        battery: Double?,
        voltage: Double?,
        odometer: Double? = null,
        latitude: Double? = null,
        longitude: Double? = null,
    ) {
        db.prepareStatement(SyncSchema.SQL_INSERT_RECORD).use { ps ->
            ps.setString(1, scooterHex)
            ps.setLong(2, sequence)
            ps.setInt(3, 1)
            ps.setLong(4, sequence)
            ps.setLong(5, wall)
            if (speed == null) ps.setNull(6, Types.REAL) else ps.setDouble(6, speed)
            if (battery == null) ps.setNull(7, Types.REAL) else ps.setDouble(7, battery)
            if (voltage == null) ps.setNull(8, Types.REAL) else ps.setDouble(8, voltage)
            if (odometer == null) ps.setNull(9, Types.REAL) else ps.setDouble(9, odometer)
            if (latitude == null) ps.setNull(10, Types.REAL) else ps.setDouble(10, latitude)
            if (longitude == null) ps.setNull(11, Types.REAL) else ps.setDouble(11, longitude)
            ps.setNull(12, Types.REAL)
            ps.setNull(13, Types.REAL)
            ps.setNull(14, Types.REAL)
            ps.setNull(15, Types.REAL)
            ps.setBytes(16, byteArrayOf(1, 2))
            ps.setLong(17, 0)
            ps.executeUpdate()
        }
    }

    private fun recordPage(scooterHex: String, after: Long, limit: Int): List<Long> =
        db.prepareStatement(SyncSchema.SQL_SELECT_SYNCED_RECORDS_PAGE).use { ps ->
            ps.setString(1, scooterHex)
            ps.setLong(2, after)
            ps.setInt(3, limit)
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getLong(1)) }
            }
        }

    private fun odometerPage(scooterHex: String): List<Double?> =
        db.prepareStatement(SyncSchema.SQL_SELECT_SYNCED_RECORDS_PAGE).use { ps ->
            ps.setString(1, scooterHex)
            ps.setLong(2, Long.MIN_VALUE)
            ps.setInt(3, 100)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val odometer = rs.getDouble(6)
                        add(if (rs.wasNull()) null else odometer)
                    }
                }
            }
        }

    /** Latitude/longitude pairs (columns 7/8) of one scooter's page, in order. */
    private fun coordinatePage(scooterHex: String): List<Pair<Double?, Double?>> =
        db.prepareStatement(SyncSchema.SQL_SELECT_SYNCED_RECORDS_PAGE).use { ps ->
            ps.setString(1, scooterHex)
            ps.setLong(2, Long.MIN_VALUE)
            ps.setInt(3, 100)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val latitude = rs.getDouble(7)
                        val latitudeOrNull = if (rs.wasNull()) null else latitude
                        val longitude = rs.getDouble(8)
                        add(latitudeOrNull to if (rs.wasNull()) null else longitude)
                    }
                }
            }
        }

    private fun recordCount(scooterHex: String): Int =
        db.prepareStatement(SyncSchema.SQL_SYNCED_RECORD_COUNT).use { ps ->
            ps.setString(1, scooterHex)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    private fun sequencesAbove(scooterHex: String, from: Long): List<Long> =
        db.prepareStatement(SyncSchema.SQL_SEQUENCES_ABOVE).use { ps ->
            ps.setString(1, scooterHex)
            ps.setLong(2, from)
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getLong(1)) }
            }
        }

    private fun writeWatermark(scooterHex: String, value: Long) {
        db.prepareStatement(SyncSchema.SQL_WRITE_WATERMARK).use { ps ->
            ps.setString(1, scooterHex)
            ps.setLong(2, value)
            ps.setLong(3, 0)
            ps.executeUpdate()
        }
    }

    private fun readWatermark(scooterHex: String): Long =
        db.prepareStatement(SyncSchema.SQL_READ_WATERMARK).use { ps ->
            ps.setString(1, scooterHex)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

    @Test
    fun `unique index rejects the same scooter and sequence`() {
        assertTrue(insertRecord("aa", 1))
        assertFalse(insertRecord("aa", 1))
        assertTrue(insertRecord("aa", 2))
        assertTrue("another scooter has its own sequence space", insertRecord("bb", 1))
    }

    @Test
    fun `ascending query feeds the walker which stops at the first hole`() {
        for (sequence in listOf(1L, 2L, 4L, 5L)) insertRecord("aa", sequence)
        insertRecord("bb", 1)

        assertEquals(listOf(1L, 2L, 4L, 5L), sequencesAbove("aa", 0))
        assertEquals(listOf(4L, 5L), sequencesAbove("aa", 2))

        val walker = ContiguousWatermark.Walker(0)
        for (sequence in sequencesAbove("aa", 0)) {
            if (!walker.offer(sequence)) break
        }
        assertEquals(2L, walker.watermark)
    }

    @Test
    fun `watermark upsert replaces and reads back`() {
        assertEquals(0L, readWatermark("aa"))
        writeWatermark("aa", 3)
        assertEquals(3L, readWatermark("aa"))
        writeWatermark("aa", 7)
        assertEquals("upsert, not a duplicate-key failure", 7L, readWatermark("aa"))
        assertEquals(0L, readWatermark("bb"))
    }

    @Test
    fun `record page is ascending, cursor based, limited and scooter scoped`() {
        insertSampleRecord("aa", 2, 2_000, speed = 10.0, battery = 80.0, voltage = 57.0)
        insertSampleRecord("aa", 1, 1_000, speed = 5.0, battery = 81.0, voltage = 58.0)
        insertSampleRecord("aa", 3, 3_000, speed = 12.0, battery = 79.0, voltage = 56.5)
        insertSampleRecord("bb", 1, 9_000, speed = 99.0, battery = 50.0, voltage = 50.0)

        assertEquals(3, recordCount("aa"))
        assertEquals(1, recordCount("bb"))
        assertEquals(0, recordCount("cc"))

        // Ordering is by sequence, not insertion order, and limited per page.
        assertEquals(listOf(1L, 2L), recordPage("aa", Long.MIN_VALUE, 2))
        // The cursor is the last sequence of the previous page.
        assertEquals(listOf(3L), recordPage("aa", 2, 2))
        assertEquals(emptyList<Long>(), recordPage("aa", 3, 2))
        // Another scooter has its own sequence space.
        assertEquals(listOf(1L), recordPage("bb", Long.MIN_VALUE, 10))
    }

    @Test
    fun `the odometer column round-trips through the page query`() {
        insertSampleRecord("aa", 1, 1_000, speed = 10.0, battery = 80.0, voltage = 57.0, odometer = 1234.5)
        insertSampleRecord("aa", 2, 2_000, speed = 10.0, battery = 79.0, voltage = 57.0)
        insertSampleRecord("aa", 3, 3_000, speed = 10.0, battery = 78.0, voltage = 57.0, odometer = 1235.0)

        // A record whose payload did not carry the odometer stays NULL, so the
        // distance accumulator sees a dropout instead of a fake zero.
        assertEquals(listOf(1234.5, null, 1235.0), odometerPage("aa"))
    }

    @Test
    fun `the coordinate columns round-trip through the page query`() {
        insertSampleRecord(
            "aa", 1, 1_000, speed = 10.0, battery = 80.0, voltage = 57.0,
            latitude = 16.991393, longitude = 73.308865,
        )
        insertSampleRecord("aa", 2, 2_000, speed = 10.0, battery = 79.0, voltage = 57.0)
        insertSampleRecord(
            "aa", 3, 3_000, speed = 10.0, battery = 78.0, voltage = 57.0,
            latitude = 16.992, longitude = 73.309,
        )

        // A record with no stored fix stays NULL/NULL (no location), exactly
        // like a missing odometer stays NULL instead of a fake zero.
        assertEquals(
            listOf(16.991393 to 73.308865, null to null, 16.992 to 73.309),
            coordinatePage("aa"),
        )
    }

    @Test
    fun `gap rows dedupe on the unique index`() {
        fun insertGap(): Boolean = db.prepareStatement(SyncSchema.SQL_INSERT_GAP).use { ps ->
            ps.setString(1, "aa")
            ps.setLong(2, 1)
            ps.setLong(3, 4)
            ps.setString(4, "relay_ttl_expired")
            ps.setLong(5, 9)
            ps.executeUpdate() > 0
        }
        assertTrue(insertGap())
        assertFalse(insertGap())
    }

    @Test
    fun `a watermarkless restored ledger resumes from its oldest stored sequence`() {
        val scooter = "ab".repeat(16)
        for (sequence in 64_589L..64_592L) insertRecord(scooter, sequence)

        // Fresh install after a history restore: records exist, but there is
        // no sync_watermarks row yet (reads as 0).
        val oldest = db.prepareStatement(SyncSchema.SQL_MIN_SYNCED_SEQUENCE).use { ps ->
            ps.setString(1, scooter)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return@use null
                val value = rs.getLong(1)
                if (rs.wasNull()) null else value
            }
        }
        assertEquals(64_589L, oldest)

        val from = ContiguousWatermark.seedFrom(0L, oldest)
        val sequences = db.prepareStatement(SyncSchema.SQL_SEQUENCES_ABOVE).use { ps ->
            ps.setString(1, scooter)
            ps.setLong(2, from)
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getLong(1)) }
            }
        }

        // The restored prefix is a leading gap, not a permanent hole: the
        // watermark advances so the phone can finally acknowledge.
        assertEquals(64_592L, ContiguousWatermark.advance(from, sequences))
    }

    @Test
    fun `a recorded hole above the seeded start still stops the walk`() {
        val scooter = "cd".repeat(16)
        insertRecord(scooter, 100)
        insertRecord(scooter, 101)
        insertRecord(scooter, 103) // hole at 102

        val from = ContiguousWatermark.seedFrom(0L, 100L)
        val sequences = db.prepareStatement(SyncSchema.SQL_SEQUENCES_ABOVE).use { ps ->
            ps.setString(1, scooter)
            ps.setLong(2, from)
            ps.executeQuery().use { rs ->
                buildList { while (rs.next()) add(rs.getLong(1)) }
            }
        }
        assertEquals(101L, ContiguousWatermark.advance(from, sequences))
    }
}
