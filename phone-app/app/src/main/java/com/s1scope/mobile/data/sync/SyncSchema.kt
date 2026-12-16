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

    const val COL_SCOOTER_ID = "scooter_id"
    const val COL_SEQUENCE = "sequence"

    // The phone stores the scooter id as lower-case hex text: it is an opaque
    // routing handle here, and TEXT keeps every query parameter a plain
    // String, which rawQuery can bind (unlike ByteArray/blobs).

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
    )

    const val SQL_INSERT_RECORD =
        "INSERT OR IGNORE INTO $TABLE_RECORDS " +
            "($COL_SCOOTER_ID, $COL_SEQUENCE, kind, monotonic_ns, wall_ms, " +
            "speed_kmh, battery_percent, pack_voltage, odometer_km, " +
            "latitude_deg, longitude_deg, payload, received_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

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

    /**
     * One ascending page of a scooter's records for the detail screen. The
     * cursor is the last sequence of the previous page, so a large backlog is
     * streamed instead of materialised at once.
     */
    const val SQL_SELECT_SYNCED_RECORDS_PAGE =
        "SELECT $COL_SEQUENCE, wall_ms, speed_kmh, battery_percent, pack_voltage, odometer_km, " +
            "latitude_deg, longitude_deg " +
            "FROM $TABLE_RECORDS WHERE $COL_SCOOTER_ID = ? AND $COL_SEQUENCE > ? " +
            "ORDER BY $COL_SEQUENCE ASC LIMIT ?"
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
