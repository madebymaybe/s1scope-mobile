package com.s1scope.mobile.data.sync

/**
 * SQL shared by the Android ledger ([com.s1scope.mobile.data.RideDatabase]) and
 * the JVM SQLite test, so the production statements are the ones under test.
 *
 * The unique index on (scooter_id, sequence) is the dedupe authority: the phone
 * may receive the same record from retries, overlapping batches or reconnects.
 */
object SyncSchema {
    const val TABLE_RECORDS = "synced_records"
    const val TABLE_GAPS = "sync_gaps"
    const val TABLE_WATERMARKS = "sync_watermarks"
    const val TABLE_BATTERY_HEALTH_ESTIMATES = "battery_health_estimates"

    const val COL_SCOOTER_ID = "scooter_id"
    const val COL_SEQUENCE = "sequence"

    // The phone stores the scooter id as lower-case hex text: it is an opaque
    // routing handle here, and TEXT keeps every query parameter a plain
    // String, which rawQuery can bind (unlike ByteArray/blobs).

    /**
     * The v6 battery-estimates table, kept separate so an upgrade from v2..v5
     * can create just it (the synced_records columns arrive via the v6
     * ALTERs). A fresh database gets it through [CREATE_TABLES] below.
     */
    val CREATE_BATTERY_HEALTH_TABLES: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS $TABLE_BATTERY_HEALTH_ESTIMATES (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            $COL_SCOOTER_ID TEXT NOT NULL,
            session_type TEXT NOT NULL,
            quality TEXT NOT NULL,
            started_at INTEGER NOT NULL,
            ended_at INTEGER NOT NULL,
            first_sequence INTEGER NOT NULL,
            last_sequence INTEGER NOT NULL,
            delta_soc_percent REAL NOT NULL,
            throughput_ah REAL NOT NULL,
            throughput_wh REAL,
            estimated_capacity_ah REAL NOT NULL,
            estimated_capacity_wh REAL,
            average_temperature_c REAL,
            sample_count INTEGER NOT NULL,
            coverage_ratio REAL NOT NULL,
            UNIQUE ($COL_SCOOTER_ID, session_type, started_at, ended_at,
                    first_sequence, last_sequence)
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS battery_health_estimates_scooter_ended " +
            "ON $TABLE_BATTERY_HEALTH_ESTIMATES ($COL_SCOOTER_ID, ended_at DESC)",
    )

    val CREATE_TABLES: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS $TABLE_RECORDS (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            $COL_SCOOTER_ID TEXT NOT NULL,
            $COL_SEQUENCE INTEGER NOT NULL,
            kind INTEGER NOT NULL,
            monotonic_ns INTEGER NOT NULL,
            wall_ms INTEGER NOT NULL,
            speed_kmh REAL,
            battery_percent REAL,
            pack_voltage REAL,
            odometer_km REAL,
            latitude_deg REAL,
            longitude_deg REAL,
            battery_current_a REAL,
            charging_current_a REAL,
            charging_voltage_v REAL,
            pack_temperature_c REAL,
            payload BLOB NOT NULL,
            received_at INTEGER NOT NULL
        )
        """.trimIndent(),
        "CREATE UNIQUE INDEX IF NOT EXISTS synced_records_scooter_sequence " +
            "ON $TABLE_RECORDS ($COL_SCOOTER_ID, $COL_SEQUENCE)",
        """
        CREATE TABLE IF NOT EXISTS $TABLE_GAPS (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            $COL_SCOOTER_ID TEXT NOT NULL,
            first_sequence INTEGER NOT NULL,
            last_sequence INTEGER NOT NULL,
            reason TEXT NOT NULL,
            received_at INTEGER NOT NULL
        )
        """.trimIndent(),
        "CREATE UNIQUE INDEX IF NOT EXISTS sync_gaps_unique " +
            "ON $TABLE_GAPS ($COL_SCOOTER_ID, first_sequence, last_sequence, reason)",
        """
        CREATE TABLE IF NOT EXISTS $TABLE_WATERMARKS (
            $COL_SCOOTER_ID TEXT PRIMARY KEY,
            through_sequence INTEGER NOT NULL,
            updated_at INTEGER NOT NULL
        )
        """.trimIndent(),
    ) + CREATE_BATTERY_HEALTH_TABLES

    const val SQL_INSERT_RECORD =
        "INSERT OR IGNORE INTO $TABLE_RECORDS " +
            "($COL_SCOOTER_ID, $COL_SEQUENCE, kind, monotonic_ns, wall_ms, " +
            "speed_kmh, battery_percent, pack_voltage, odometer_km, " +
            "latitude_deg, longitude_deg, battery_current_a, charging_current_a, " +
            "charging_voltage_v, pack_temperature_c, payload, received_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

    /**
     * Relay-ledger v4: the odometer is sampled inside the node payload, and
     * without a column for it a synced ride could never show distance, average
     * speed or efficiency. Existing rows keep their data and read NULL here
     * (rendered as "-"), because the old payload is still intact but was not
     * decoded for this field.
     */
    const val MIGRATION_V4_ADD_ODOMETER_KM =
        "ALTER TABLE $TABLE_RECORDS ADD COLUMN odometer_km REAL"

    /**
     * Relay-ledger v5: the node's GPS fix (protocol fields 31/32) is stored
     * flattened next to the payload so a synced ride can draw its trail.
     * Existing rows keep their data and read NULL here (no location shown),
     * because the old payload is still intact but was not decoded for these
     * fields when it was stored.
     */
    const val MIGRATION_V5_ADD_LATITUDE_DEG =
        "ALTER TABLE $TABLE_RECORDS ADD COLUMN latitude_deg REAL"

    const val MIGRATION_V5_ADD_LONGITUDE_DEG =
        "ALTER TABLE $TABLE_RECORDS ADD COLUMN longitude_deg REAL"

    /**
     * Relay-ledger v6: the coulomb-counting inputs of the battery estimator
     * (protocol fields 9/27/30/19) are stored flattened next to the payload.
     * Existing rows keep their data and read NULL here (the estimator simply
     * has no current/temperature for those records), because the old payload
     * is still intact but was not decoded for these fields when it was stored.
     */
    const val MIGRATION_V6_ADD_BATTERY_CURRENT_A =
        "ALTER TABLE $TABLE_RECORDS ADD COLUMN battery_current_a REAL"

    const val MIGRATION_V6_ADD_CHARGING_CURRENT_A =
        "ALTER TABLE $TABLE_RECORDS ADD COLUMN charging_current_a REAL"

    const val MIGRATION_V6_ADD_CHARGING_VOLTAGE_V =
        "ALTER TABLE $TABLE_RECORDS ADD COLUMN charging_voltage_v REAL"

    const val MIGRATION_V6_ADD_PACK_TEMPERATURE_C =
        "ALTER TABLE $TABLE_RECORDS ADD COLUMN pack_temperature_c REAL"

    /** Battery-estimate columns, in [SQL_SELECT_BATTERY_HEALTH_ESTIMATES] order. */
    const val BATTERY_HEALTH_ESTIMATE_COLUMNS =
        "$COL_SCOOTER_ID, session_type, quality, started_at, ended_at, " +
            "first_sequence, last_sequence, delta_soc_percent, throughput_ah, " +
            "throughput_wh, estimated_capacity_ah, estimated_capacity_wh, " +
            "average_temperature_c, sample_count, coverage_ratio"

    /**
     * One estimate insert. `INSERT OR IGNORE` against the table's unique
     * session key makes a rebuild that somehow repeats a session harmless;
     * the rebuild itself deletes the scooter's rows first (see
     * [SQL_DELETE_BATTERY_HEALTH_ESTIMATES]), so this is belt and braces.
     */
    const val SQL_INSERT_BATTERY_HEALTH_ESTIMATE =
        "INSERT OR IGNORE INTO $TABLE_BATTERY_HEALTH_ESTIMATES " +
            "($BATTERY_HEALTH_ESTIMATE_COLUMNS) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

    const val SQL_DELETE_BATTERY_HEALTH_ESTIMATES =
        "DELETE FROM $TABLE_BATTERY_HEALTH_ESTIMATES WHERE $COL_SCOOTER_ID = ?"

    /** One scooter's estimates, newest session first. */
    const val SQL_SELECT_BATTERY_HEALTH_ESTIMATES =
        "SELECT $BATTERY_HEALTH_ESTIMATE_COLUMNS " +
            "FROM $TABLE_BATTERY_HEALTH_ESTIMATES WHERE $COL_SCOOTER_ID = ? " +
            "ORDER BY ended_at DESC, started_at DESC, first_sequence DESC"

    /** Streams stored sequences above a watermark in ascending order. */
    const val SQL_SEQUENCES_ABOVE =
        "SELECT $COL_SEQUENCE FROM $TABLE_RECORDS " +
            "WHERE $COL_SCOOTER_ID = ? AND $COL_SEQUENCE > ? ORDER BY $COL_SEQUENCE ASC"

    const val SQL_READ_WATERMARK =
        "SELECT through_sequence FROM $TABLE_WATERMARKS WHERE $COL_SCOOTER_ID = ?"

    const val SQL_WRITE_WATERMARK =
        "INSERT OR REPLACE INTO $TABLE_WATERMARKS ($COL_SCOOTER_ID, through_sequence, updated_at) " +
            "VALUES (?, ?, ?)"

    const val SQL_INSERT_GAP =
        "INSERT OR IGNORE INTO $TABLE_GAPS " +
            "($COL_SCOOTER_ID, first_sequence, last_sequence, reason, received_at) " +
            "VALUES (?, ?, ?, ?, ?)"

    const val SQL_SELECT_GAPS =
        "SELECT $COL_SCOOTER_ID, first_sequence, last_sequence, reason, received_at " +
            "FROM $TABLE_GAPS ORDER BY received_at DESC, id DESC LIMIT ?"

    const val SQL_COUNT_GAPS = "SELECT COUNT(*) FROM $TABLE_GAPS"

    const val SQL_SYNCED_SUMMARIES =
        "SELECT $COL_SCOOTER_ID, COUNT(*) AS record_count, " +
            "MIN($COL_SEQUENCE) AS first_sequence, MAX($COL_SEQUENCE) AS last_sequence, " +
            "MIN(wall_ms) AS earliest_wall, MAX(wall_ms) AS latest_wall " +
            "FROM $TABLE_RECORDS " +
            "GROUP BY $COL_SCOOTER_ID ORDER BY latest_wall DESC"

    const val SQL_SYNCED_RECORD_COUNT =
        "SELECT COUNT(*) FROM $TABLE_RECORDS WHERE $COL_SCOOTER_ID = ?"

    /** Oldest stored sequence for one scooter (the ledger's start), or NULL. */
    const val SQL_MIN_SYNCED_SEQUENCE =
        "SELECT MIN($COL_SEQUENCE) FROM $TABLE_RECORDS WHERE $COL_SCOOTER_ID = ?"

    /**
     * Sequence of the record at a 0-based offset in ascending sequence order,
     * or no row when the offset is past the end. The history detail uses it to
     * start a capped read at the newest window instead of the oldest.
     */
    const val SQL_SYNCED_SEQUENCE_AT =
        "SELECT $COL_SEQUENCE FROM $TABLE_RECORDS WHERE $COL_SCOOTER_ID = ? " +
            "ORDER BY $COL_SEQUENCE ASC LIMIT 1 OFFSET ?"

    /**
     * The most recently stored synced record across all scooters (by phone
     * receipt time), used as the last-resort home-screen fallback when no
     * live, stream or persisted last-known state exists.
     */
    const val SQL_LATEST_SYNCED_RECORD =
        "SELECT $COL_SCOOTER_ID, $COL_SEQUENCE, wall_ms, speed_kmh, battery_percent, " +
            "pack_voltage, odometer_km, latitude_deg, longitude_deg, battery_current_a, " +
            "charging_current_a, charging_voltage_v, pack_temperature_c, received_at " +
            "FROM $TABLE_RECORDS ORDER BY received_at DESC, $COL_SEQUENCE DESC LIMIT 1"

    /**
     * One ascending page of a scooter's records for the detail screen. The
     * cursor is the last sequence of the previous page, so a large backlog is
     * streamed instead of materialised at once.
     */
    const val SQL_SELECT_SYNCED_RECORDS_PAGE =
        "SELECT $COL_SEQUENCE, wall_ms, speed_kmh, battery_percent, pack_voltage, odometer_km, " +
            "latitude_deg, longitude_deg, battery_current_a, charging_current_a, " +
            "charging_voltage_v, pack_temperature_c " +
            "FROM $TABLE_RECORDS WHERE $COL_SCOOTER_ID = ? AND $COL_SEQUENCE > ? " +
            "ORDER BY $COL_SEQUENCE ASC LIMIT ?"

    /**
     * Every synced record in wall-clock order (all scooters). Used by
     * history-wide analyses such as charge-session detection, which need the
     * whole stream rather than one scooter's page.
     */
    const val SQL_SELECT_ALL_SAMPLES =
        "SELECT $COL_SEQUENCE, wall_ms, speed_kmh, battery_percent, pack_voltage, odometer_km, " +
            "latitude_deg, longitude_deg, battery_current_a, charging_current_a, " +
            "charging_voltage_v, pack_temperature_c " +
            "FROM $TABLE_RECORDS ORDER BY wall_ms ASC, $COL_SCOOTER_ID ASC, $COL_SEQUENCE ASC"
}

/**
 * Contiguity rule for the acknowledgement watermark.
 *
 * Starting just above the last durable watermark, a sequence counts only when
 * every sequence in between is present. A hole stops the walk, so the phone
 * never acknowledges across records it does not have. Duplicates and
 * out-of-order input are harmless because the input is treated as a set.
 */
object ContiguousWatermark {
    /**
     * Effective starting watermark when no watermark has been persisted yet
     * (`from == 0`).
     *
     * A phone that restored a history backup starts with records from
     * wherever the previous install's export began (e.g. sequence 64589),
     * not from 1. Walking contiguity from 0 would stop at that first "hole"
     * and leave the watermark at 0 forever, so the phone would never send a
     * single acknowledgement. The oldest stored record therefore marks the
     * start of this phone's history: the missing 1..first-1 prefix is a
     * leading gap, not a hole. An existing watermark (`from > 0`) is never
     * moved backwards, and a ledger starting at 1 keeps `from = 0`.
     */
    fun seedFrom(from: Long, firstStoredSequence: Long?): Long =
        if (from > 0L || firstStoredSequence == null || firstStoredSequence <= 1L) {
            from
        } else {
            firstStoredSequence - 1L
        }

    fun advance(from: Long, storedSequences: Iterable<Long>): Long {
        val walker = Walker(from)
        val sorted = storedSequences.asSequence().filter { it > from }.distinct().sorted()
        for (sequence in sorted) {
            if (!walker.offer(sequence)) break
        }
        return walker.watermark
    }

    /**
     * Incremental walk for streamed input (a database cursor). Memory use is
     * constant regardless of how many records are stored.
     */
    class Walker(from: Long) {
        var watermark: Long = from
            private set

        private var expected = from + 1

        /**
         * Offers one sequence. Duplicates and already-covered values are
         * ignored. Returns false when the sequence is past a hole; a later
         * offer of the missing sequence can still fill it and advance.
         */
        fun offer(sequence: Long): Boolean {
            if (sequence < expected) return true // duplicate or already covered
            if (sequence != expected) return false // hole
            expected++
            watermark = expected - 1
            return true
        }
    }
}
