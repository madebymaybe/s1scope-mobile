package com.s1scope.mobile.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.s1scope.mobile.data.sync.BatchStoreResult
import com.s1scope.mobile.data.sync.ContiguousWatermark
import com.s1scope.mobile.data.sync.Hex
import com.s1scope.mobile.data.sync.ScooterWatermark
import com.s1scope.mobile.data.sync.SyncGap
import com.s1scope.mobile.data.sync.SyncSchema
import com.s1scope.mobile.data.sync.SyncStore
import com.s1scope.mobile.data.sync.SyncedHistoryPaging
import com.s1scope.mobile.data.sync.SyncedRecord
import com.s1scope.mobile.data.sync.SyncedSample
import com.s1scope.mobile.data.sync.SyncedSummary

data class RideSample(
    val recordedAt: Long,
    val speedKmh: Double?,
    val batteryPercent: Double?,
    val packVoltage: Double?,
    val motorCurrent: Double?,
    val odometerKm: Double?,
    val charging: Boolean?,
    val vehicleState: String?,
    val faultCount: Int,
    /**
     * The scooter's fix at this poll, validated as a pair (both null when
     * there was no usable fix — see [RideTrail]). Defaults keep the many
     * test/legacy constructions that predate stored coordinates working.
     */
    val latitudeDeg: Double? = null,
    val longitudeDeg: Double? = null,
)

data class RideSummary(
    val id: Long,
    val host: String,
    val startedAt: Long,
    val endedAt: Long?,
    val sampleCount: Int,
    val maxSpeedKmh: Double?,
    val minBatteryPercent: Double?,
    val maxBatteryPercent: Double?,
    val odometerDeltaKm: Double?,
    /** Why the ride was closed (idle, disconnected, stopped, interrupted…). */
    val endReason: String? = null,
    /**
     * Full summary computed from the samples (distance, speeds, battery,
     * efficiency). Null only for rows built by tests or old call sites; the
     * history UI falls back to the projected fields above.
     */
    val stats: RideSummaryStats? = null,
)

/**
 * Minimal SQLite ride log. Every successful poll appends one sample; a ride
 * row groups the samples of one continuous connection.
 */
class RideDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DATABASE_NAME,
    null,
    DATABASE_VERSION,
), SyncStore {

    override fun onCreate(db: SQLiteDatabase) {
        createRideTables(db)
        createSyncTables(db)
    }

    private fun createRideTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE rides (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                host TEXT NOT NULL,
                started_at INTEGER NOT NULL,
                ended_at INTEGER,
                end_reason TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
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
                latitude_deg REAL,
                longitude_deg REAL,
                charging INTEGER,
                vehicle_state TEXT,
                fault_count INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY (ride_id) REFERENCES rides (id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX ride_samples_ride_id ON ride_samples (ride_id)")
    }

    private fun createSyncTables(db: SQLiteDatabase) {
        for (statement in SyncSchema.CREATE_TABLES) db.execSQL(statement)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Incremental migration: existing rides are kept. v2 adds the relay
        // sync ledger, v3 the end reason of a ride, v4 the odometer column of
        // the sync ledger, v5 the GPS columns of both ledgers.
        if (oldVersion < 2) createSyncTables(db)
        if (oldVersion < 3) db.execSQL("ALTER TABLE rides ADD COLUMN end_reason TEXT")
        // A database created by the v2 block above already has the v5 schema,
        // so only a ledger from v2/v3 needs the odometer column added and
        // only a ledger from v2..v4 needs the coordinate columns.
        if (oldVersion in 2..3) db.execSQL(SyncSchema.MIGRATION_V4_ADD_ODOMETER_KM)
        if (oldVersion in 2..4) {
            db.execSQL(SyncSchema.MIGRATION_V5_ADD_LATITUDE_DEG)
            db.execSQL(SyncSchema.MIGRATION_V5_ADD_LONGITUDE_DEG)
        }
        // ride_samples exists in every version that can reach this upgrade,
        // and no creation path above adds these columns to it.
        if (oldVersion < 5) {
            db.execSQL(RideQueries.MIGRATION_V5_ADD_LATITUDE_DEG)
            db.execSQL(RideQueries.MIGRATION_V5_ADD_LONGITUDE_DEG)
        }
    }

    fun insertRide(host: String, startedAt: Long): Long =
        writableDatabase.insertOrThrow(
            "rides",
            null,
            ContentValues().apply {
                put("host", host)
                put("started_at", startedAt)
            },
        )

    fun closeRide(rideId: Long, endedAt: Long, reason: String? = null) {
        writableDatabase.update(
            "rides",
            ContentValues().apply {
                put("ended_at", endedAt)
                if (reason == null) putNull("end_reason") else put("end_reason", reason)
            },
            "id = ?",
            arrayOf(rideId.toString()),
        )
    }

    /**
     * Rides that were never closed, oldest first, with the newest sample's
     * values. A process death leaves these behind; the session controller
     * either closes them as interrupted or adopts them.
     */
    fun queryOpenRides(): List<OpenRide> =
        readableDatabase.rawQuery(RideQueries.OPEN_RIDES, null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        OpenRide(
                            id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                            host = cursor.getString(cursor.getColumnIndexOrThrow("host")),
                            startedAt = cursor.getLong(cursor.getColumnIndexOrThrow("started_at")),
                            lastActivityAt =
                                cursor.getLong(cursor.getColumnIndexOrThrow("last_activity")),
                            lastSpeedKmh = cursor.doubleOrNull("last_speed"),
                            lastOdometerKm = cursor.doubleOrNull("last_odometer"),
                        )
                    )
                }
            }
        }

    fun insertSample(rideId: Long, state: ScooterState, recordedAt: Long): Long {
        // Sanitised again here (the poll path already sanitises via
        // RideInput.fromState) so no caller can persist a half/invalid fix.
        val (latitudeDeg, longitudeDeg) = RideTrail.sanitizedPair(state.latitude, state.longitude)
        val values = ContentValues().apply {
            put("ride_id", rideId)
            put("recorded_at", recordedAt)
            putNullable("speed_kmh", state.speedKmh)
            putNullable("battery_percent", state.batteryPercent)
            putNullable("pack_voltage", state.packVoltage)
            putNullable("motor_current", state.motorCurrent)
            putNullable("odometer_km", state.odometerKm)
            putNullable("latitude_deg", latitudeDeg)
            putNullable("longitude_deg", longitudeDeg)
            if (state.charging == null) putNull("charging")
            else put("charging", if (state.charging) 1 else 0)
            putNullable("vehicle_state", state.vehicleState)
            put("fault_count", state.faults.size)
        }
        return writableDatabase.insertOrThrow("ride_samples", null, values)
    }

    fun queryRides(packCapacityWh: Double? = null): List<RideSummary> {
        val sql = """
            SELECT r.id, r.host, r.started_at, r.ended_at, r.end_reason,
                   COUNT(s.id) AS sample_count,
                   MAX(s.speed_kmh) AS max_speed,
                   MIN(s.battery_percent) AS min_battery,
                   MAX(s.battery_percent) AS max_battery
            FROM rides r
            LEFT JOIN ride_samples s ON s.ride_id = r.id
            GROUP BY r.id
            ORDER BY r.started_at DESC
        """.trimIndent()
        val stats = queryRideStats(packCapacityWh)
        return readableDatabase.rawQuery(sql, null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow("id"))
                    val summary = RideSummary(
                        id = id,
                        host = cursor.getString(cursor.getColumnIndexOrThrow("host")),
                        startedAt = cursor.getLong(cursor.getColumnIndexOrThrow("started_at")),
                        endedAt = cursor.longOrNull("ended_at"),
                        sampleCount = cursor.getInt(cursor.getColumnIndexOrThrow("sample_count")),
                        maxSpeedKmh = cursor.doubleOrNull("max_speed"),
                        minBatteryPercent = cursor.doubleOrNull("min_battery"),
                        maxBatteryPercent = cursor.doubleOrNull("max_battery"),
                        // Robust accumulation, not MAX-MIN: a parked source
                        // switch must not look like travel.
                        odometerDeltaKm = stats[id]?.distanceKm,
                        endReason = cursor.stringOrNull("end_reason"),
                        stats = stats[id],
                    )
                    if (summary.isMeaningful()) add(summary)
                }
            }
        }
    }

    /**
     * Full per-ride summary from consecutive samples, one scan for all rides:
     * the same [RideSummaryAccumulator] the detail screen uses on its samples.
     * Ordered so each ride's samples are contiguous.
     */
    private fun queryRideStats(packCapacityWh: Double?): Map<Long, RideSummaryStats> {
        val sql = """
            SELECT ride_id, recorded_at, speed_kmh, battery_percent, odometer_km, pack_voltage
            FROM ride_samples
            ORDER BY ride_id, recorded_at
        """.trimIndent()
        val accumulators = HashMap<Long, RideSummaryAccumulator>()
        readableDatabase.rawQuery(sql, null).use { cursor ->
            val rideCol = cursor.getColumnIndexOrThrow("ride_id")
            val atCol = cursor.getColumnIndexOrThrow("recorded_at")
            val speedCol = cursor.getColumnIndexOrThrow("speed_kmh")
            val batteryCol = cursor.getColumnIndexOrThrow("battery_percent")
            val odoCol = cursor.getColumnIndexOrThrow("odometer_km")
            val voltageCol = cursor.getColumnIndexOrThrow("pack_voltage")
            while (cursor.moveToNext()) {
                val rideId = cursor.getLong(rideCol)
                accumulators.getOrPut(rideId) { RideSummaryAccumulator(packCapacityWh) }.add(
                    recordedAt = cursor.getLong(atCol),
                    speedKmh = if (cursor.isNull(speedCol)) null else cursor.getDouble(speedCol),
                    batteryPercent =
                        if (cursor.isNull(batteryCol)) null else cursor.getDouble(batteryCol),
                    odometerKm = if (cursor.isNull(odoCol)) null else cursor.getDouble(odoCol),
                    packVoltage =
                        if (cursor.isNull(voltageCol)) null else cursor.getDouble(voltageCol),
                )
            }
        }
        return accumulators.mapValues { it.value.result() }
    }

    fun querySamples(rideId: Long): List<RideSample> {
        val sql = """
            SELECT recorded_at, speed_kmh, battery_percent, pack_voltage,
                   motor_current, odometer_km, charging, vehicle_state, fault_count,
                   latitude_deg, longitude_deg
            FROM ride_samples
            WHERE ride_id = ?
            ORDER BY recorded_at ASC
        """.trimIndent()
        return readableDatabase.rawQuery(sql, arrayOf(rideId.toString())).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    // Re-validated as a pair on the way out: rows written
                    // before v5 read NULL, and a stale/hand-edited invalid
                    // pair can never become a trail point downstream.
                    val (latitudeDeg, longitudeDeg) = RideTrail.sanitizedPair(
                        cursor.doubleOrNull("latitude_deg"),
                        cursor.doubleOrNull("longitude_deg"),
                    )
                    add(
                        RideSample(
                            recordedAt = cursor.getLong(cursor.getColumnIndexOrThrow("recorded_at")),
                            speedKmh = cursor.doubleOrNull("speed_kmh"),
                            batteryPercent = cursor.doubleOrNull("battery_percent"),
                            packVoltage = cursor.doubleOrNull("pack_voltage"),
                            motorCurrent = cursor.doubleOrNull("motor_current"),
                            odometerKm = cursor.doubleOrNull("odometer_km"),
                            charging = cursor.intOrNull("charging")?.let { it == 1 },
                            vehicleState = cursor.stringOrNull("vehicle_state"),
                            faultCount = cursor.getInt(cursor.getColumnIndexOrThrow("fault_count")),
                            latitudeDeg = latitudeDeg,
                            longitudeDeg = longitudeDeg,
                        )
                    )
                }
            }
        }
    }

    /**
     * A connection session with no motion and no real distance is not a ride.
     * Rows are kept in the database (nothing is deleted) but hidden from the
     * history list so pre-fix idle sessions do not clutter it.
     */
    private fun RideSummary.isMeaningful(): Boolean {
        val speed = maxSpeedKmh ?: 0.0
        val distance = odometerDeltaKm ?: 0.0
        return speed > MIN_RIDE_SPEED_KMH || distance >= MIN_RIDE_DISTANCE_KM
    }

    // --- relay sync ledger ------------------------------------------------

    /**
     * Inserts records with `INSERT OR IGNORE` (the unique index dedupes), then
     * advances each scooter's contiguous watermark. One transaction: the
     * watermark returned here is durable, which is what lets the client ack.
     */
    override fun recordBatch(records: List<SyncedRecord>): BatchStoreResult {
        if (records.isEmpty()) return BatchStoreResult(0, 0, emptyList())
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            var inserted = 0
            val scooters = LinkedHashMap<String, ByteArray>()
            for (record in records) {
                // Sanitised again here (the decoder already sanitises) so a
                // hand-built SyncedRecord cannot persist a half/invalid fix.
                val (latitudeDeg, longitudeDeg) =
                    RideTrail.sanitizedPair(record.latitudeDeg, record.longitudeDeg)
                val rowId = db.insertWithOnConflict(
                    SyncSchema.TABLE_RECORDS,
                    null,
                    ContentValues().apply {
                        put(SyncSchema.COL_SCOOTER_ID, Hex.encode(record.scooterId))
                        put(SyncSchema.COL_SEQUENCE, record.sequence)
                        put("kind", record.kind)
                        put("monotonic_ns", record.monotonicNanos)
                        put("wall_ms", record.wallClockMillis)
                        putNullable("speed_kmh", record.speedKmh)
                        putNullable("battery_percent", record.batteryPercent)
                        putNullable("pack_voltage", record.packVoltage)
                        putNullable("odometer_km", record.odometerKm)
                        putNullable("latitude_deg", latitudeDeg)
                        putNullable("longitude_deg", longitudeDeg)
                        put("payload", record.payload)
                        put("received_at", now)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
                if (rowId != -1L) inserted++
                scooters.putIfAbsent(Hex.encode(record.scooterId), record.scooterId)
            }
            val watermarks = scooters.values.map { scooterId ->
                val current = readWatermark(db, scooterId)
                val next = advanceWatermark(db, scooterId, current)
                if (next != current) writeWatermark(db, scooterId, next, now)
                ScooterWatermark(scooterId, next)
            }
            db.setTransactionSuccessful()
            return BatchStoreResult(inserted, records.size - inserted, watermarks)
        } finally {
            db.endTransaction()
        }
    }

    override fun watermark(scooterId: ByteArray): Long = readWatermark(readableDatabase, scooterId)

    private fun readWatermark(db: SQLiteDatabase, scooterId: ByteArray): Long =
        db.rawQuery(SyncSchema.SQL_READ_WATERMARK, arrayOf(Hex.encode(scooterId))).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }

    private fun advanceWatermark(db: SQLiteDatabase, scooterId: ByteArray, from: Long): Long {
        val walker = ContiguousWatermark.Walker(from)
        db.rawQuery(
            SyncSchema.SQL_SEQUENCES_ABOVE,
            arrayOf(Hex.encode(scooterId), from.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                if (!walker.offer(cursor.getLong(0))) break
            }
        }
        return walker.watermark
    }

    private fun writeWatermark(db: SQLiteDatabase, scooterId: ByteArray, value: Long, now: Long) {
        db.execSQL(
            SyncSchema.SQL_WRITE_WATERMARK,
            arrayOf<Any>(Hex.encode(scooterId), value, now),
        )
    }

    override fun recordGap(gap: SyncGap): Boolean {
        if (Hex.decode(gap.scooterIdHex) == null) return false
        return writableDatabase.insertWithOnConflict(
            SyncSchema.TABLE_GAPS,
            null,
            ContentValues().apply {
                put(SyncSchema.COL_SCOOTER_ID, gap.scooterIdHex)
                put("first_sequence", gap.firstSequence)
                put("last_sequence", gap.lastSequence)
                put("reason", gap.reason)
                put("received_at", gap.receivedAt)
            },
            SQLiteDatabase.CONFLICT_IGNORE,
        ) != -1L
    }

    override fun gaps(limit: Int): List<SyncGap> =
        readableDatabase.rawQuery(SyncSchema.SQL_SELECT_GAPS, arrayOf(limit.toString()))
            .use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(
                            SyncGap(
                                scooterIdHex = cursor.getString(0),
                                firstSequence = cursor.getLong(1),
                                lastSequence = cursor.getLong(2),
                                reason = cursor.getString(3),
                                receivedAt = cursor.getLong(4),
                            )
                        )
                    }
                }
            }

    override fun gapCount(): Int =
        readableDatabase.rawQuery(SyncSchema.SQL_COUNT_GAPS, null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }

    override fun syncedSummaries(): List<SyncedSummary> =
        readableDatabase.rawQuery(SyncSchema.SQL_SYNCED_SUMMARIES, null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        SyncedSummary(
                            scooterIdHex = cursor.getString(0),
                            recordCount = cursor.getInt(1),
                            firstSequence = cursor.getLong(2),
                            lastSequence = cursor.getLong(3),
                            earliestWallClockMillis = cursor.getLong(4),
                            latestWallClockMillis = cursor.getLong(5),
                        )
                    )
                }
            }
        }

    override fun syncedRecordCount(scooterIdHex: String): Int =
        readableDatabase.rawQuery(SyncSchema.SQL_SYNCED_RECORD_COUNT, arrayOf(scooterIdHex))
            .use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }

    /**
     * Ascending, cursor-based page of one scooter's synced records. The detail
     * screen streams pages with [SyncedHistoryPaging] so a large backlog is
     * never materialised as one list.
     */
    override fun syncedRecords(
        scooterIdHex: String,
        afterSequence: Long,
        limit: Int,
    ): List<SyncedSample> =
        readableDatabase.rawQuery(
            SyncSchema.SQL_SELECT_SYNCED_RECORDS_PAGE,
            arrayOf(scooterIdHex, afterSequence.toString(), limit.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    // As in querySamples: re-validated as a pair on read.
                    val (latitudeDeg, longitudeDeg) = RideTrail.sanitizedPair(
                        cursor.doubleOrNull("latitude_deg"),
                        cursor.doubleOrNull("longitude_deg"),
                    )
                    add(
                        SyncedSample(
                            sequence = cursor.getLong(0),
                            recordedAt = cursor.getLong(1),
                            speedKmh = cursor.doubleOrNull("speed_kmh"),
                            batteryPercent = cursor.doubleOrNull("battery_percent"),
                            packVoltage = cursor.doubleOrNull("pack_voltage"),
                            odometerKm = cursor.doubleOrNull("odometer_km"),
                            latitudeDeg = latitudeDeg,
                            longitudeDeg = longitudeDeg,
                        )
                    )
                }
            }
        }

    private fun ContentValues.putNullable(key: String, value: String?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun ContentValues.putNullable(key: String, value: Double?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun Cursor.longOrNull(column: String): Long? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getLong(index)
    }

    private fun Cursor.intOrNull(column: String): Int? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getInt(index)
    }

    private fun Cursor.doubleOrNull(column: String): Double? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getDouble(index)
    }

    private fun Cursor.stringOrNull(column: String): String? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getString(index)
    }

    private companion object {
        const val DATABASE_NAME = "s1scope_rides.db"

        /** v5 adds the latitude/longitude columns of both ledgers. */
        const val DATABASE_VERSION = 5

        /** Below this a session never moved. */
        const val MIN_RIDE_SPEED_KMH = 0.5

        /** Below this the odometer never showed real travel. */
        const val MIN_RIDE_DISTANCE_KM = 0.01
    }
}
