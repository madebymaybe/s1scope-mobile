package com.s1scope.mobile.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.s1scope.mobile.data.sync.BatchStoreResult
import com.s1scope.mobile.data.sync.ContiguousWatermark
import com.s1scope.mobile.data.sync.Hex
import com.s1scope.mobile.data.sync.LatestSyncedSample
import com.s1scope.mobile.data.sync.ScooterWatermark
import com.s1scope.mobile.data.sync.SyncGap
import com.s1scope.mobile.data.sync.SyncSchema
import com.s1scope.mobile.data.sync.SyncStore
import com.s1scope.mobile.data.sync.SyncedHistoryPaging
import com.s1scope.mobile.data.sync.SyncedRecord
import com.s1scope.mobile.data.sync.SyncedSample
import com.s1scope.mobile.data.sync.SyncedSummary
import java.util.UUID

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
                ride_uuid TEXT NOT NULL UNIQUE,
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

    /** The v6 estimates table (also part of [SyncSchema.CREATE_TABLES]). */
    private fun createBatteryHealthEstimateTables(db: SQLiteDatabase) {
        for (statement in SyncSchema.CREATE_BATTERY_HEALTH_TABLES) db.execSQL(statement)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Incremental migration: existing rides are kept. v2 adds the relay
        // sync ledger, v3 the end reason of a ride, v4 the odometer column of
        // the sync ledger, v5 the GPS columns of both ledgers, v6 the
        // coulomb-counting columns and the battery-estimates table.
        if (oldVersion < 2) createSyncTables(db)
        if (oldVersion < 3) db.execSQL("ALTER TABLE rides ADD COLUMN end_reason TEXT")
        // A database created by the v2 block above already has the current
        // schema, so only a ledger that pre-dates each column needs it added.
        if (oldVersion in 2..3) db.execSQL(SyncSchema.MIGRATION_V4_ADD_ODOMETER_KM)
        if (oldVersion in 2..4) {
            db.execSQL(SyncSchema.MIGRATION_V5_ADD_LATITUDE_DEG)
            db.execSQL(SyncSchema.MIGRATION_V5_ADD_LONGITUDE_DEG)
        }
        if (oldVersion in 2..5) {
            db.execSQL(SyncSchema.MIGRATION_V6_ADD_BATTERY_CURRENT_A)
            db.execSQL(SyncSchema.MIGRATION_V6_ADD_CHARGING_CURRENT_A)
            db.execSQL(SyncSchema.MIGRATION_V6_ADD_CHARGING_VOLTAGE_V)
            db.execSQL(SyncSchema.MIGRATION_V6_ADD_PACK_TEMPERATURE_C)
        }
        // IF NOT EXISTS: harmless for a ledger just created above, and the
        // only way a v2..v5 ledger gains the estimates table.
        if (oldVersion < 6) createBatteryHealthEstimateTables(db)
        // ride_samples exists in every version that can reach this upgrade,
        // and no creation path above adds these columns to it.
        if (oldVersion < 5) {
            db.execSQL(RideQueries.MIGRATION_V5_ADD_LATITUDE_DEG)
            db.execSQL(RideQueries.MIGRATION_V5_ADD_LONGITUDE_DEG)
        }
        // v7 adds a stable ride UUID so backup/restore can merge rides
        // idempotently. Existing rows get a generated value before the
        // unique index enforces it.
        if (oldVersion < 7) {
            db.execSQL("ALTER TABLE rides ADD COLUMN ride_uuid TEXT")
            db.execSQL(
                "UPDATE rides SET ride_uuid = lower(hex(randomblob(16))) " +
                    "WHERE ride_uuid IS NULL"
            )
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS rides_ride_uuid ON rides (ride_uuid)"
            )
        }
    }

    fun insertRide(host: String, startedAt: Long): Long =
        writableDatabase.insertOrThrow(
            "rides",
            null,
            ContentValues().apply {
                put("ride_uuid", UUID.randomUUID().toString())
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
            // Oldest record each scooter ALREADY had before this batch. A
            // restored history (records imported with no watermark row) is
            // detected by this being non-null, so its missing prefix is a
            // leading gap and the watermark can start advancing.
            val oldestBefore = records
                .map { Hex.encode(it.scooterId) }
                .distinct()
                .associateWith { hex -> oldestSyncedSequence(db, hex) }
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
                        putNullable("battery_current_a", record.batteryCurrentA)
                        putNullable("charging_current_a", record.chargingCurrentA)
                        putNullable("charging_voltage_v", record.chargingVoltageV)
                        putNullable("pack_temperature_c", record.packTemperatureC)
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
                val next = advanceWatermark(
                    db,
                    scooterId,
                    current,
                    seedFromOldestWhenMissing = oldestBefore[Hex.encode(scooterId)] != null,
                )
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

    internal fun readWatermark(db: SQLiteDatabase, scooterId: ByteArray): Long =
        db.rawQuery(SyncSchema.SQL_READ_WATERMARK, arrayOf(Hex.encode(scooterId))).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }

    /** Oldest stored record sequence for one scooter, or null when empty. */
    internal fun oldestSyncedSequence(db: SQLiteDatabase, scooterHex: String): Long? =
        db.rawQuery(
            SyncSchema.SQL_MIN_SYNCED_SEQUENCE,
            arrayOf(scooterHex),
        ).use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
        }

    /**
     * Advances contiguity for [scooterId] from [from].
     *
     * When [seedFromOldestWhenMissing] is true and no watermark exists yet
     * (`from == 0`), the walk starts one before the ledger's oldest stored
     * record: a restored history begins at whatever sequence the export
     * started from (e.g. 64589), and walking from 0 would stop at that
     * leading gap forever, so the phone would never acknowledge anything.
     * A normal fresh ledger passes false and keeps the strict from-1 rule.
     */
    internal fun advanceWatermark(
        db: SQLiteDatabase,
        scooterId: ByteArray,
        from: Long,
        seedFromOldestWhenMissing: Boolean = false,
    ): Long {
        val scooterHex = Hex.encode(scooterId)
        val seeded = if (from == 0L && seedFromOldestWhenMissing) {
            ContiguousWatermark.seedFrom(from, oldestSyncedSequence(db, scooterHex))
        } else {
            from
        }
        val walker = ContiguousWatermark.Walker(seeded)
        db.rawQuery(
            SyncSchema.SQL_SEQUENCES_ABOVE,
            arrayOf(scooterHex, seeded.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                if (!walker.offer(cursor.getLong(0))) break
            }
        }
        return walker.watermark
    }

    internal fun writeWatermark(db: SQLiteDatabase, scooterId: ByteArray, value: Long, now: Long) {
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

    override fun latestSyncedSample(): LatestSyncedSample? =
        readableDatabase.rawQuery(SyncSchema.SQL_LATEST_SYNCED_RECORD, null).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            // Same pair revalidation as syncedRecords.
            val (latitudeDeg, longitudeDeg) = RideTrail.sanitizedPair(
                cursor.doubleOrNull("latitude_deg"),
                cursor.doubleOrNull("longitude_deg"),
            )
            LatestSyncedSample(
                scooterIdHex = cursor.getString(0),
                sample = SyncedSample(
                    sequence = cursor.getLong(1),
                    recordedAt = cursor.getLong(2),
                    speedKmh = cursor.doubleOrNull("speed_kmh"),
                    batteryPercent = cursor.doubleOrNull("battery_percent"),
                    packVoltage = cursor.doubleOrNull("pack_voltage"),
                    odometerKm = cursor.doubleOrNull("odometer_km"),
                    latitudeDeg = latitudeDeg,
                    longitudeDeg = longitudeDeg,
                    batteryCurrentA = cursor.doubleOrNull("battery_current_a"),
                    chargingCurrentA = cursor.doubleOrNull("charging_current_a"),
                    chargingVoltageV = cursor.doubleOrNull("charging_voltage_v"),
                    packTemperatureC = cursor.doubleOrNull("pack_temperature_c"),
                ),
                receivedAtMillis = cursor.getLong(13),
            )
        }

    override fun syncedRecordSequenceAt(scooterIdHex: String, offset: Int): Long? {
        if (offset < 0) return null
        return readableDatabase.rawQuery(
            SyncSchema.SQL_SYNCED_SEQUENCE_AT,
            arrayOf(scooterIdHex, offset.toString()),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
    }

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
                            batteryCurrentA = cursor.doubleOrNull("battery_current_a"),
                            chargingCurrentA = cursor.doubleOrNull("charging_current_a"),
                            chargingVoltageV = cursor.doubleOrNull("charging_voltage_v"),
                            packTemperatureC = cursor.doubleOrNull("pack_temperature_c"),
                        )
                    )
                }
            }
        }

    /** Wipes every locally recorded ride and all synced history (unpair). */
    fun deleteAllHistory() {
        writableDatabase.beginTransaction()
        try {
            writableDatabase.delete("rides", null, null)
            writableDatabase.delete("ride_samples", null, null)
            writableDatabase.delete(SyncSchema.TABLE_RECORDS, null, null)
            writableDatabase.delete(SyncSchema.TABLE_GAPS, null, null)
            writableDatabase.delete(SyncSchema.TABLE_WATERMARKS, null, null)
            writableDatabase.delete(SyncSchema.TABLE_BATTERY_HEALTH_ESTIMATES, null, null)
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    /**
     * Every synced record in wall-clock order, for history-wide analyses
     * (charge sessions). Unlike [syncedRecords] it is not scoped to one
     * scooter and has no cursor: its callers are one-shot screens.
     */
    fun allSyncedSamples(): List<SyncedSample> =
        readableDatabase.rawQuery(SyncSchema.SQL_SELECT_ALL_SAMPLES, null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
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
                            batteryCurrentA = cursor.doubleOrNull("battery_current_a"),
                            chargingCurrentA = cursor.doubleOrNull("charging_current_a"),
                            chargingVoltageV = cursor.doubleOrNull("charging_voltage_v"),
                            packTemperatureC = cursor.doubleOrNull("pack_temperature_c"),
                        )
                    )
                }
            }
        }

    // --- battery capacity / SOH estimates ----------------------------------
    //
    // Estimates are a pure function of the synced_records stream, so they are
    // rebuilt wholesale per scooter (delete + re-insert in one transaction)
    // whenever history is loaded or a sync import lands. At this data scale a
    // full recompute is cheap, and rebuilding — rather than incrementally
    // appending — is what makes the operation idempotent: running it twice
    // leaves exactly the same rows, never duplicates.

    /**
     * Recomputes one scooter's estimates from its synced records and replaces
     * the stored rows atomically. Returns how many estimates were stored.
     * Records are paged in sequence order (the estimator needs all of them,
     * but the page cursor keeps each read bounded).
     */
    fun rebuildBatteryHealthEstimates(
        scooterIdHex: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val scooterHex = scooterIdHex.lowercase()
        val inputs = mutableListOf<BatteryHealthSampleInput>()
        var after = Long.MIN_VALUE
        while (true) {
            val page = syncedRecords(
                scooterHex,
                afterSequence = after,
                limit = SyncedHistoryPaging.PAGE_SIZE,
            )
            if (page.isEmpty()) break
            page.mapTo(inputs) { BatteryHealthSampleInput.fromSynced(it) }
            after = SyncedHistoryPaging.nextAfter(page) ?: break
            if (page.size < SyncedHistoryPaging.PAGE_SIZE) break
        }
        val estimates = BatteryHealthEstimator.estimate(
            scooterHex,
            inputs,
            BatteryHealthEstimatorConfig(nowMs = nowMs),
        )
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL(
                SyncSchema.SQL_DELETE_BATTERY_HEALTH_ESTIMATES,
                arrayOf<Any>(scooterHex),
            )
            for (estimate in estimates) {
                db.insertWithOnConflict(
                    SyncSchema.TABLE_BATTERY_HEALTH_ESTIMATES,
                    null,
                    estimate.toContentValues(),
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return estimates.size
    }

    /** Rebuilds estimates for every scooter that has synced records. */
    fun rebuildAllBatteryHealthEstimates(
        nowMs: Long = System.currentTimeMillis(),
    ): Int = syncedSummaries().sumOf { rebuildBatteryHealthEstimates(it.scooterIdHex, nowMs) }

    /** One scooter's stored estimates, newest session first. */
    fun queryBatteryHealthEstimates(scooterIdHex: String): List<BatteryHealthEstimate> =
        readableDatabase.rawQuery(
            SyncSchema.SQL_SELECT_BATTERY_HEALTH_ESTIMATES,
            arrayOf(scooterIdHex.lowercase()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    // A row with an unrecognised enum name (a future schema
                    // written by a newer build) is skipped, never crashed on.
                    val type = cursor.getString(1)
                        ?.let { runCatching { BatteryHealthSessionType.valueOf(it) }.getOrNull() }
                        ?: continue
                    val quality = cursor.getString(2)
                        ?.let { runCatching { BatteryHealthQuality.valueOf(it) }.getOrNull() }
                        ?: continue
                    add(
                        BatteryHealthEstimate(
                            scooterIdHex = cursor.getString(0),
                            sessionType = type,
                            quality = quality,
                            startedAtMs = cursor.getLong(3),
                            endedAtMs = cursor.getLong(4),
                            firstSequence = cursor.getLong(5),
                            lastSequence = cursor.getLong(6),
                            deltaSocPercent = cursor.getDouble(7),
                            throughputAh = cursor.getDouble(8),
                            throughputWh = cursor.doubleOrNull("throughput_wh"),
                            estimatedCapacityAh = cursor.getDouble(10),
                            estimatedCapacityWh = cursor.doubleOrNull("estimated_capacity_wh"),
                            averageTemperatureC = cursor.doubleOrNull("average_temperature_c"),
                            sampleCount = cursor.getInt(13),
                            coverageRatio = cursor.getDouble(14),
                        ),
                    )
                }
            }
        }

    private fun BatteryHealthEstimate.toContentValues(): ContentValues = ContentValues().apply {
        put(SyncSchema.COL_SCOOTER_ID, scooterIdHex.lowercase())
        put("session_type", sessionType.name)
        put("quality", quality.name)
        put("started_at", startedAtMs)
        put("ended_at", endedAtMs)
        put("first_sequence", firstSequence)
        put("last_sequence", lastSequence)
        put("delta_soc_percent", deltaSocPercent)
        put("throughput_ah", throughputAh)
        putNullable("throughput_wh", throughputWh)
        put("estimated_capacity_ah", estimatedCapacityAh)
        putNullable("estimated_capacity_wh", estimatedCapacityWh)
        putNullable("average_temperature_c", averageTemperatureC)
        put("sample_count", sampleCount)
        put("coverage_ratio", coverageRatio)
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

        /** v7 adds the stable ride UUID used by history backup/restore. */
        const val DATABASE_VERSION = 7

        /** Below this a session never moved. */
        const val MIN_RIDE_SPEED_KMH = 0.5

        /** Below this the odometer never showed real travel. */
        const val MIN_RIDE_DISTANCE_KM = 0.01
    }
}
