package com.s1scope.mobile.data.sync

import com.s1scope.mobile.data.BatteryHealthEstimate
import com.s1scope.mobile.data.BatteryHealthQuality
import com.s1scope.mobile.data.BatteryHealthSessionType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Types

/**
 * Exercises the battery-estimates table SQL ([SyncSchema]) against real
 * SQLite, including the rebuild contract the Android ledger relies on:
 * delete a scooter's rows, re-insert the recomputed ones — twice must leave
 * exactly one copy of each session, and other scooters untouched.
 */
class BatteryHealthEstimatesSqlTest {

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

    private fun estimate(
        scooter: String = "aabb",
        endedAtMs: Long,
        type: BatteryHealthSessionType = BatteryHealthSessionType.CHARGE,
        capacityWh: Double? = 950.0,
    ) = BatteryHealthEstimate(
        scooterIdHex = scooter,
        sessionType = type,
        quality = BatteryHealthQuality.GOOD,
        startedAtMs = endedAtMs - 3_600_000L,
        endedAtMs = endedAtMs,
        firstSequence = endedAtMs / 1_000,
        lastSequence = endedAtMs / 1_000 + 50,
        deltaSocPercent = if (type == BatteryHealthSessionType.CHARGE) 55.0 else -55.0,
        throughputAh = 10.0,
        throughputWh = capacityWh?.let { it * 0.55 },
        estimatedCapacityAh = 18.0,
        estimatedCapacityWh = capacityWh,
        averageTemperatureC = 28.5,
        sampleCount = 60,
        coverageRatio = 0.98,
    )

    private fun insertEstimate(estimate: BatteryHealthEstimate): Int =
        db.prepareStatement(SyncSchema.SQL_INSERT_BATTERY_HEALTH_ESTIMATE).use { ps ->
            ps.setString(1, estimate.scooterIdHex)
            ps.setString(2, estimate.sessionType.name)
            ps.setString(3, estimate.quality.name)
            ps.setLong(4, estimate.startedAtMs)
            ps.setLong(5, estimate.endedAtMs)
            ps.setLong(6, estimate.firstSequence)
            ps.setLong(7, estimate.lastSequence)
            ps.setDouble(8, estimate.deltaSocPercent)
            ps.setDouble(9, estimate.throughputAh)
            if (estimate.throughputWh == null) ps.setNull(10, Types.REAL)
            else ps.setDouble(10, estimate.throughputWh)
            ps.setDouble(11, estimate.estimatedCapacityAh)
            if (estimate.estimatedCapacityWh == null) ps.setNull(12, Types.REAL)
            else ps.setDouble(12, estimate.estimatedCapacityWh)
            if (estimate.averageTemperatureC == null) ps.setNull(13, Types.REAL)
            else ps.setDouble(13, estimate.averageTemperatureC)
            ps.setInt(14, estimate.sampleCount)
            ps.setDouble(15, estimate.coverageRatio)
            ps.executeUpdate()
        }

    /** The production rebuild shape: delete the scooter's rows, insert fresh. */
    private fun rebuild(scooter: String, estimates: List<BatteryHealthEstimate>) {
        db.prepareStatement(SyncSchema.SQL_DELETE_BATTERY_HEALTH_ESTIMATES).use { ps ->
            ps.setString(1, scooter)
            ps.executeUpdate()
        }
        estimates.forEach(::insertEstimate)
    }

    private fun selectEstimates(scooter: String): List<BatteryHealthEstimate> =
        db.prepareStatement(SyncSchema.SQL_SELECT_BATTERY_HEALTH_ESTIMATES).use { ps ->
            ps.setString(1, scooter)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        fun doubleOrNull(column: String): Double? {
                            val value = rs.getDouble(column)
                            return if (rs.wasNull()) null else value
                        }
                        add(
                            BatteryHealthEstimate(
                                scooterIdHex = rs.getString(1),
                                sessionType = BatteryHealthSessionType.valueOf(rs.getString(2)),
                                quality = BatteryHealthQuality.valueOf(rs.getString(3)),
                                startedAtMs = rs.getLong(4),
                                endedAtMs = rs.getLong(5),
                                firstSequence = rs.getLong(6),
                                lastSequence = rs.getLong(7),
                                deltaSocPercent = rs.getDouble(8),
                                throughputAh = rs.getDouble(9),
                                throughputWh = doubleOrNull("throughput_wh"),
                                estimatedCapacityAh = rs.getDouble(11),
                                estimatedCapacityWh = doubleOrNull("estimated_capacity_wh"),
                                averageTemperatureC = doubleOrNull("average_temperature_c"),
                                sampleCount = rs.getInt(14),
                                coverageRatio = rs.getDouble(15),
                            ),
                        )
                    }
                }
            }
        }

    @Test
    fun `estimates round-trip and read back newest first`() {
        val older = estimate(endedAtMs = 2_000_000L)
        val newer = estimate(
            endedAtMs = 5_000_000L,
            type = BatteryHealthSessionType.DISCHARGE,
            capacityWh = null, // Ah-only estimate: Wh columns stay NULL
        )
        insertEstimate(older)
        insertEstimate(newer)

        val rows = selectEstimates("aabb")

        assertEquals(listOf(newer, older), rows)
        assertNull(rows[0].estimatedCapacityWh)
        assertNull(rows[0].throughputWh)
        assertTrue(selectEstimates("ccdd").isEmpty())
    }

    @Test
    fun `rebuilding twice leaves one copy of each session and spares other scooters`() {
        val estimates = listOf(
            estimate(endedAtMs = 2_000_000L),
            estimate(endedAtMs = 5_000_000L),
        )
        val otherScooter = estimate(scooter = "ccdd", endedAtMs = 9_000_000L)
        insertEstimate(otherScooter)

        rebuild("aabb", estimates)
        rebuild("aabb", estimates)

        assertEquals(estimates.reversed(), selectEstimates("aabb"))
        assertEquals(listOf(otherScooter), selectEstimates("ccdd"))
    }

    @Test
    fun `inserting the same session again is ignored by the unique key`() {
        val estimate = estimate(endedAtMs = 2_000_000L)
        assertEquals(1, insertEstimate(estimate))
        assertEquals("duplicate session ignored", 0, insertEstimate(estimate))
        assertEquals(1, selectEstimates("aabb").size)
    }
}
