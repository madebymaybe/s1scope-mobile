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
            ps.setBytes(9, byteArrayOf(1, 2))
            ps.setLong(10, 0)
            ps.executeUpdate() > 0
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
}
