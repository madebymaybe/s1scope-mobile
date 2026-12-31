package com.s1scope.mobile.data.backup

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.s1scope.mobile.data.RideDatabase
import com.s1scope.mobile.data.sync.Hex
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Base64
import org.json.JSONObject

/** Counts of what a restore did; duplicates are merged, never deleted. */
data class RestoreSummary(
    val restoredRides: Int,
    val skippedRides: Int,
    val restoredRideSamples: Int,
    val skippedRideSamples: Int,
    val restoredSyncedRecords: Int,
    val duplicateSyncedRecords: Int,
    val restoredGaps: Int,
    val packCapacityWh: Double?,
)

/**
 * User-managed encrypted/plain history backup.
 *
 * Scope: locally recorded rides + samples, synced relay records, advisory
 * gaps and the pack capacity. Credentials and device identity are deliberately
 * excluded (phone id, relay identity private key, scooter API key, BLE
 * secret/counter, pairing state) so a restored backup can never clone or
 * rebind a device identity: the replacement phone pairs fresh at the scooter
 * and only history moves.
 *
 * Format: line-delimited JSON. The first line is a header (format, version,
 * encryption parameters when a password was given); every following line is
 * one record (`meta`, `ride`, `ride_sample`, `synced_record`, `sync_gap`) and
 * the stream ends with an `end` line carrying counts, so a truncated plain
 * file is detected too. Encrypted files wrap chunks of complete lines in
 * ChaCha20-Poly1305 with a per-chunk nonce and an AAD binding the header and
 * chunk index (no reordering, no cross-file splicing).
 *
 * Restore is merge-and-dedupe inside one SQLite transaction: synced records
 * dedupe on `(scooter_id, sequence)`, gaps on their unique key, and rides on
 * their stable UUID (a ride already present is skipped with its samples).
 * Watermarks are advanced from the merged records instead of restoring a raw
 * value. Any invalid, truncated or unauthenticated file rolls back untouched.
 */
object HistoryBackup {
    const val FORMAT = "s1scope-history-backup"
    const val VERSION = 1

    private const val HEADER_FORMAT_KEY = "format"
    private const val TYPE_KEY = "type"
    private const val CHUNK_BYTES = 64 * 1024
    private const val CIPHER_NAME = "chacha20-poly1305"
    private const val KDF_NAME = "argon2id"

    private val RIDE_SAMPLE_COLUMNS = listOf(
        "recorded_at", "speed_kmh", "battery_percent", "pack_voltage", "motor_current",
        "odometer_km", "latitude_deg", "longitude_deg", "charging", "vehicle_state",
        "fault_count",
    )

    fun export(
        db: RideDatabase,
        packCapacityWh: Double?,
        password: String,
        output: OutputStream,
    ) {
        val writer = BufferedWriter(OutputStreamWriter(output, StandardCharsets.UTF_8))
        val salt = if (password.isBlank()) null else BackupCrypto.randomBytes(BackupCrypto.SALT_BYTES)
        val header = headerJson(salt != null, salt)
        val headerLine = header.toString()
        writer.write(headerLine)
        writer.write("\n")

        var key: ByteArray? = null
        try {
            val sink: LineSink = if (salt != null) {
                key = deriveKey(password, salt)
                EncryptingLineSink(
                    writer = writer,
                    key = key!!,
                    headerBytes = headerLine.toByteArray(StandardCharsets.UTF_8),
                )
            } else {
                PlainLineSink(writer)
            }

            sink.write(
                JSONObject()
                    .put(TYPE_KEY, "meta")
                    .put("pack_capacity_wh", packCapacityWh ?: JSONObject.NULL)
                    .toString()
            )

            var rides = 0
            var samples = 0
            db.readableDatabase.rawQuery(
                "SELECT id, ride_uuid, host, started_at, ended_at, end_reason " +
                    "FROM rides ORDER BY id",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val rideId = cursor.getLong(0)
                    val ride = JSONObject()
                        .put(TYPE_KEY, "ride")
                        .put("ride_uuid", cursor.getString(1))
                        .put("host", cursor.getString(2))
                        .put("started_at", cursor.getLong(3))
                    putNullable(ride, "ended_at", cursor, 4)
                    putNullable(ride, "end_reason", cursor, 5)
                    sink.write(ride.toString())
                    rides++

                    db.readableDatabase.rawQuery(
                        "SELECT ${RIDE_SAMPLE_COLUMNS.joinToString()} " +
                            "FROM ride_samples WHERE ride_id = ? ORDER BY id",
                        arrayOf(rideId.toString()),
                    ).use { sampleCursor ->
                        while (sampleCursor.moveToNext()) {
                            val sample = JSONObject().put(TYPE_KEY, "ride_sample")
                            sample.put("ride_uuid", cursor.getString(1))
                            for (index in RIDE_SAMPLE_COLUMNS.indices) {
                                putColumn(sample, RIDE_SAMPLE_COLUMNS[index], sampleCursor, index)
                            }
                            sink.write(sample.toString())
                            samples++
                        }
                    }
                }
            }

            val synced = exportTable(db, "synced_records", setOf("id"), "synced_record", sink)
            val gaps = exportTable(db, "sync_gaps", setOf("id"), "sync_gap", sink)

            sink.write(
                JSONObject()
                    .put(TYPE_KEY, "end")
                    .put("rides", rides)
                    .put("ride_samples", samples)
                    .put("synced_records", synced)
                    .put("sync_gaps", gaps)
                    .toString()
            )
            sink.finish()
            writer.flush()
        } finally {
            key?.fill(0)
        }
    }

    fun restore(
        db: RideDatabase,
        password: String,
        input: InputStream,
    ): RestoreSummary {
        val source = BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8))
        val headerLine = source.readLine()
            ?: throw BackupException("The selected file is empty.")
        val header = parseHeader(headerLine)

        var key: ByteArray? = null
        try {
            val reader: LineReader = if (header.encrypted) {
                if (password.isBlank()) {
                    throw BackupException("This backup is encrypted. Enter its password.")
                }
                key = deriveKey(password, header.salt!!, header.cost!!)
                DecryptingLineReader(source, key!!, headerLine.toByteArray(StandardCharsets.UTF_8))
            } else {
                PlainLineReader(source)
            }
            return restoreLines(db, reader)
        } finally {
            key?.fill(0)
        }
    }

    // --- restore ----------------------------------------------------------

    private fun restoreLines(db: RideDatabase, reader: LineReader): RestoreSummary {
        val database = db.writableDatabase
        val columns = mapOf(
            "rides" to tableColumns(database, "rides"),
            "ride_samples" to tableColumns(database, "ride_samples"),
            "synced_records" to tableColumns(database, "synced_records"),
            "sync_gaps" to tableColumns(database, "sync_gaps"),
        )
        var restoredRides = 0
        var skippedRides = 0
        var restoredSamples = 0
        var skippedSamples = 0
        var restoredSynced = 0
        var duplicateSynced = 0
        var restoredGaps = 0
        var packCapacityWh: Double? = null
        var currentRideId: Long? = null
        val touchedScooters = LinkedHashSet<String>()
        var seenRides = 0
        var seenSamples = 0
        var seenSynced = 0
        var seenGaps = 0
        var end: JSONObject? = null

        database.beginTransaction()
        try {
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                val row = try {
                    JSONObject(line)
                } catch (error: Exception) {
                    throw BackupException("The backup file is corrupted.", error)
                }
                when (row.optString(TYPE_KEY)) {
                    "meta" -> {
                        if (!row.isNull("pack_capacity_wh")) {
                            packCapacityWh = row.optDouble("pack_capacity_wh", Double.NaN)
                                .takeIf { it > 0.0 && !it.isNaN() }
                        }
                    }

                    "ride" -> {
                        seenRides++
                        val rideUuid = row.optString("ride_uuid")
                        if (rideUuid.isBlank()) {
                            throw BackupException("The backup contains a ride without an id.")
                        }
                        val existing = findRideId(database, rideUuid)
                        if (existing != null) {
                            skippedRides++
                            currentRideId = null
                        } else {
                            val values = BackupRowCodec.toValues(
                                row, columns.getValue("rides"), setOf("id", "ride_uuid")
                            ) + ("ride_uuid" to rideUuid)
                            currentRideId = insertRow(database, "rides", values, false)
                            restoredRides++
                        }
                    }

                    "ride_sample" -> {
                        seenSamples++
                        val rideId = currentRideId
                        if (rideId == null) {
                            skippedSamples++
                        } else {
                            val values = BackupRowCodec.toValues(
                                row, columns.getValue("ride_samples"), setOf("id", "ride_id")
                            ) + ("ride_id" to rideId)
                            insertRow(database, "ride_samples", values, false)
                            restoredSamples++
                        }
                    }

                    "synced_record" -> {
                        seenSynced++
                        val values = BackupRowCodec.toValues(
                            row, columns.getValue("synced_records"), setOf("id")
                        )
                        val inserted = insertRow(database, "synced_records", values, true)
                        if (inserted == -1L) duplicateSynced++ else restoredSynced++
                        (values["scooter_id"] as? String)?.let(touchedScooters::add)
                    }

                    "sync_gap" -> {
                        seenGaps++
                        val values = BackupRowCodec.toValues(
                            row, columns.getValue("sync_gaps"), setOf("id")
                        )
                        if (insertRow(database, "sync_gaps", values, true) != -1L) restoredGaps++
                    }

                    "end" -> end = row

                    else -> throw BackupException("The backup contains an unknown record type.")
                }
            }

            val endRow = end ?: throw BackupException("The backup is incomplete (missing end marker).")
            if (endRow.optInt("rides", -1) != seenRides ||
                endRow.optInt("ride_samples", -1) != seenSamples ||
                endRow.optInt("synced_records", -1) != seenSynced ||
                endRow.optInt("sync_gaps", -1) != seenGaps
            ) {
                throw BackupException("The backup is incomplete or corrupted.")
            }

            // Advance each scooter's contiguous watermark from the merged
            // records instead of restoring a raw cursor value.
            val now = System.currentTimeMillis()
            for (scooterHex in touchedScooters) {
                val scooterId = Hex.decode(scooterHex) ?: continue
                val current = db.readWatermark(database, scooterId)
                // Seed from the ledger's oldest record: a restore into a
                // fresh install starts at the export's first sequence, not 1,
                // and that missing prefix must not block acks forever.
                val next = db.advanceWatermark(
                    database,
                    scooterId,
                    current,
                    seedFromOldestWhenMissing = true,
                )
                if (next != current) db.writeWatermark(database, scooterId, next, now)
            }

            database.setTransactionSuccessful()
            return RestoreSummary(
                restoredRides = restoredRides,
                skippedRides = skippedRides,
                restoredRideSamples = restoredSamples,
                skippedRideSamples = skippedSamples,
                restoredSyncedRecords = restoredSynced,
                duplicateSyncedRecords = duplicateSynced,
                restoredGaps = restoredGaps,
                packCapacityWh = packCapacityWh,
            )
        } finally {
            database.endTransaction()
        }
    }

    private fun findRideId(db: SQLiteDatabase, rideUuid: String): Long? =
        db.rawQuery("SELECT id FROM rides WHERE ride_uuid = ?", arrayOf(rideUuid)).use {
            if (it.moveToFirst()) it.getLong(0) else null
        }

    private fun insertRow(
        db: SQLiteDatabase,
        table: String,
        values: Map<String, Any?>,
        ignoreConflict: Boolean,
    ): Long {
        val content = ContentValues()
        for ((key, value) in values) {
            when (value) {
                null -> content.putNull(key)
                is Long -> content.put(key, value)
                is Int -> content.put(key, value)
                is Double -> content.put(key, value)
                is String -> content.put(key, value)
                is ByteArray -> content.put(key, value)
                else -> throw BackupException("The backup contains an unsupported value.")
            }
        }
        return if (ignoreConflict) {
            db.insertWithOnConflict(table, null, content, SQLiteDatabase.CONFLICT_IGNORE)
        } else {
            db.insertOrThrow(table, null, content)
        }
    }

    // --- export helpers ---------------------------------------------------

    private fun exportTable(
        db: RideDatabase,
        table: String,
        skip: Set<String>,
        type: String,
        sink: LineSink,
    ): Int {
        var count = 0
        db.readableDatabase.rawQuery("SELECT * FROM $table ORDER BY id", null).use { cursor ->
            while (cursor.moveToNext()) {
                val row = JSONObject().put(TYPE_KEY, type)
                for (index in 0 until cursor.columnCount) {
                    val name = cursor.getColumnName(index)
                    if (name in skip) continue
                    putColumn(row, name, cursor, index)
                }
                sink.write(row.toString())
                count++
            }
        }
        return count
    }

    private fun putColumn(target: JSONObject, name: String, cursor: Cursor, index: Int) {
        when (cursor.getType(index)) {
            Cursor.FIELD_TYPE_NULL -> target.put(name, JSONObject.NULL)
            Cursor.FIELD_TYPE_INTEGER -> target.put(name, cursor.getLong(index))
            Cursor.FIELD_TYPE_FLOAT -> target.put(name, cursor.getDouble(index))
            Cursor.FIELD_TYPE_STRING -> target.put(name, cursor.getString(index))
            Cursor.FIELD_TYPE_BLOB -> target.put(
                name,
                Base64.getEncoder().encodeToString(cursor.getBlob(index)),
            )
            else -> target.put(name, JSONObject.NULL)
        }
    }

    private fun putNullable(target: JSONObject, name: String, cursor: Cursor, index: Int) {
        when (cursor.getType(index)) {
            Cursor.FIELD_TYPE_NULL -> target.put(name, JSONObject.NULL)
            Cursor.FIELD_TYPE_INTEGER -> target.put(name, cursor.getLong(index))
            Cursor.FIELD_TYPE_FLOAT -> target.put(name, cursor.getDouble(index))
            Cursor.FIELD_TYPE_STRING -> target.put(name, cursor.getString(index))
            else -> target.put(name, JSONObject.NULL)
        }
    }

    // --- header -----------------------------------------------------------

    internal fun headerJson(encrypted: Boolean, salt: ByteArray?): JSONObject {
        val header = JSONObject()
            .put(HEADER_FORMAT_KEY, FORMAT)
            .put("version", VERSION)
            .put("encrypted", encrypted)
            .put("created_at", System.currentTimeMillis())
        if (salt != null) {
            val cost = BackupCrypto.DEFAULT_COST
            header
                .put("cipher", CIPHER_NAME)
                .put("kdf", KDF_NAME)
                .put("salt", Base64.getEncoder().encodeToString(salt))
                .put("argon2_iterations", cost.iterations)
                .put("argon2_memory_kib", cost.memoryKib)
                .put("argon2_parallelism", cost.parallelism)
        }
        return header
    }

    internal data class Header(
        val encrypted: Boolean,
        val cost: BackupCrypto.Argon2Cost? = null,
        val salt: ByteArray? = null,
    )

    internal fun parseHeader(line: String): Header {
        val header = try {
            JSONObject(line)
        } catch (error: Exception) {
            throw BackupException("This is not an S1Scope backup file.", error)
        }
        if (header.optString(HEADER_FORMAT_KEY) != FORMAT) {
            throw BackupException("This is not an S1Scope backup file.")
        }
        val version = header.optInt("version", -1)
        if (version != VERSION) {
            throw BackupException("Unsupported backup version ($version).")
        }
        if (!header.optBoolean("encrypted", false)) return Header(encrypted = false)
        if (header.optString("cipher") != CIPHER_NAME || header.optString("kdf") != KDF_NAME) {
            throw BackupException("Unsupported backup encryption.")
        }
        val salt = decodeBase64(header.optString("salt"))
            ?: throw BackupException("The backup header is corrupted.")
        if (salt.size < BackupCrypto.SALT_BYTES) {
            throw BackupException("The backup header is corrupted.")
        }
        val cost = BackupCrypto.Argon2Cost(
            iterations = header.optInt("argon2_iterations", -1),
            memoryKib = header.optInt("argon2_memory_kib", -1),
            parallelism = header.optInt("argon2_parallelism", -1),
        )
        if (!cost.isAcceptable()) {
            throw BackupException("Unsupported backup encryption parameters.")
        }
        return Header(encrypted = true, cost = cost, salt = salt)
    }

    // --- line transport ---------------------------------------------------

    internal interface LineSink {
        fun write(line: String)
        fun finish()
    }

    internal class PlainLineSink(private val writer: BufferedWriter) : LineSink {
        override fun write(line: String) {
            writer.write(line)
            writer.write("\n")
        }

        override fun finish() = Unit
    }

    internal class EncryptingLineSink(
        private val writer: BufferedWriter,
        private val key: ByteArray,
        private val headerBytes: ByteArray,
    ) : LineSink {
        private val buffer = StringBuilder()
        private var chunkIndex = 0L

        override fun write(line: String) {
            buffer.append(line).append('\n')
            if (buffer.length >= CHUNK_BYTES) flushChunk()
        }

        override fun finish() = flushChunk()

        private fun flushChunk() {
            if (buffer.isEmpty()) return
            val plaintext = buffer.toString().toByteArray(StandardCharsets.UTF_8)
            buffer.setLength(0)
            val (nonce, ciphertext) = BackupCrypto.encryptChunk(
                key,
                chunkAad(headerBytes, chunkIndex),
                plaintext,
            )
            plaintext.fill(0)
            chunkIndex++
            writer.write(Base64.getEncoder().encodeToString(nonce))
            writer.write(" ")
            writer.write(Base64.getEncoder().encodeToString(ciphertext))
            writer.write("\n")
        }
    }

    internal interface LineReader {
        fun readLine(): String?
    }

    internal class PlainLineReader(private val reader: BufferedReader) : LineReader {
        override fun readLine(): String? = reader.readLine()
    }

    internal class DecryptingLineReader(
        private val reader: BufferedReader,
        private val key: ByteArray,
        private val headerBytes: ByteArray,
    ) : LineReader {
        private val pending = ArrayDeque<String>()
        private var chunkIndex = 0L

        override fun readLine(): String? {
            while (pending.isEmpty()) {
                val line = reader.readLine() ?: return null
                if (line.isBlank()) continue
                val separator = line.indexOf(' ')
                if (separator <= 0) throw BackupException("The backup file is corrupted.")
                val nonce = decodeBase64(line.substring(0, separator))
                    ?: throw BackupException("The backup file is corrupted.")
                val ciphertext = decodeBase64(line.substring(separator + 1))
                    ?: throw BackupException("The backup file is corrupted.")
                val plaintext = try {
                    BackupCrypto.decryptChunk(
                        key, nonce, chunkAad(headerBytes, chunkIndex), ciphertext
                    )
                } catch (error: Exception) {
                    throw BackupException("Wrong password or corrupted backup file.", error)
                }
                chunkIndex++
                plaintext.toString(StandardCharsets.UTF_8)
                    .split('\n')
                    .filter { it.isNotEmpty() }
                    .forEach(pending::addLast)
                plaintext.fill(0)
            }
            return pending.removeFirst()
        }
    }

    internal fun chunkAad(headerBytes: ByteArray, index: Long): ByteArray =
        headerBytes + ByteBuffer.allocate(8).putLong(index).array()

    internal fun deriveKey(
        password: String,
        salt: ByteArray,
        cost: BackupCrypto.Argon2Cost = BackupCrypto.DEFAULT_COST,
    ): ByteArray {
        val chars = password.toCharArray()
        return try {
            BackupCrypto.deriveKey(chars, salt, cost)
        } finally {
            chars.fill('\u0000')
        }
    }

    internal fun decodeBase64(value: String): ByteArray? =
        try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun tableColumns(db: SQLiteDatabase, table: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            while (cursor.moveToNext()) {
                out[cursor.getString(1)] = cursor.getString(2).uppercase()
            }
        }
        return out
    }
}

/** Converts one backup JSON row to typed database values, using the real schema. */
object BackupRowCodec {
    fun toValues(
        row: JSONObject,
        columns: Map<String, String>,
        skip: Set<String>,
    ): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (key in row.keys()) {
            if (key in skip || key !in columns) continue
            val value = row.get(key)
            if (value == JSONObject.NULL) {
                out[key] = null
                continue
            }
            val type = columns.getValue(key).uppercase()
            out[key] = when {
                type.contains("BLOB") -> {
                    if (value !is String) throw BackupException("The backup contains a malformed value.")
                    try {
                        Base64.getDecoder().decode(value)
                    } catch (_: IllegalArgumentException) {
                        throw BackupException("The backup contains a malformed value.")
                    }
                }
                value is Boolean -> if (value) 1L else 0L
                value is Int -> value.toLong()
                value is Long -> value
                value is Number -> value.toDouble()
                value is String -> value
                else -> throw BackupException("The backup contains an unsupported value.")
            }
        }
        return out
    }
}
