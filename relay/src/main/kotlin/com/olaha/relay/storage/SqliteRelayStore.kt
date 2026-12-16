package com.olaha.relay.storage

import com.google.protobuf.ByteString
import com.olaha.relay.util.sha256
import com.olaha.relay.util.sha256Hex
import com.olaha.relay.util.toHex
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * SQLite metadata + ciphertext files on disk.
 *
 * Structural invariants implemented here (see CONTRACT_SPEC §4, §5, §8 and
 * ADR-0004):
 *  - ciphertext is stored byte-for-byte and never parsed or logged;
 *  - dedupe on (scooter_id, phone_id, batch_id): exact retry is idempotent,
 *    different bytes/metadata for the same key is a conflict, never replaced;
 *  - no eviction under quota pressure; per-scooter and global caps reject;
 *  - TTL expiry produces an advisory gap, never asserted loss;
 *  - ack cursors are persistent, monotonic, and bounded by what was delivered.
 *
 * Writes are crash-safe: ciphertext goes to a temp file, is fsynced, atomically
 * renamed into place, and only then is metadata committed. Startup recovery
 * removes orphan files and quarantines metadata whose ciphertext vanished.
 */
class SqliteRelayStore(
    val dataDir: Path,
    private val clock: () -> Long = System::currentTimeMillis,
) : Closeable {

    private val log = LoggerFactory.getLogger(SqliteRelayStore::class.java)
    private val lock = ReentrantLock()
    private val dbPath: Path = dataDir.resolve("relay.db")
    private val tmpDir: Path = dataDir.resolve("tmp")
    private val ciphertextDir: Path = dataDir.resolve("ciphertext")
    private val connection: Connection
    private var closed = false

    init {
        Files.createDirectories(dataDir)
        Files.createDirectories(tmpDir)
        Files.createDirectories(ciphertextDir)
        Class.forName("org.sqlite.JDBC")
        connection = DriverManager.getConnection("jdbc:sqlite:$dbPath")
        configure()
        createSchema()
    }

    private fun configure() {
        connection.createStatement().use { st ->
            st.execute("PRAGMA journal_mode=WAL")
            st.execute("PRAGMA synchronous=FULL")
            st.execute("PRAGMA foreign_keys=ON")
            st.execute("PRAGMA busy_timeout=5000")
        }
    }

    private fun createSchema() {
        val statements = listOf(
            """
            CREATE TABLE IF NOT EXISTS batches (
              scooter_id BLOB NOT NULL,
              phone_id BLOB NOT NULL,
              batch_id BLOB NOT NULL,
              first_sequence INTEGER NOT NULL,
              last_sequence INTEGER NOT NULL,
              kind INTEGER NOT NULL,
              envelope_version INTEGER NOT NULL,
              ciphertext_size INTEGER NOT NULL,
              ciphertext_path TEXT NOT NULL,
              ciphertext_sha256 TEXT NOT NULL,
              accepted_at_unix_ms INTEGER NOT NULL,
              expires_at_unix_ms INTEGER NOT NULL,
              PRIMARY KEY (scooter_id, phone_id, batch_id)
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_batches_expiry ON batches(expires_at_unix_ms)",
            "CREATE INDEX IF NOT EXISTS idx_batches_delivery ON batches(phone_id, scooter_id, first_sequence)",
            """
            CREATE TABLE IF NOT EXISTS phones (
              scooter_id BLOB NOT NULL,
              phone_id BLOB NOT NULL,
              identity_public_key BLOB NOT NULL,
              registered_at_unix_ms INTEGER NOT NULL,
              revoked INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY (scooter_id, phone_id)
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_phones_phone ON phones(phone_id)",
            """
            CREATE TABLE IF NOT EXISTS acks (
              scooter_id BLOB NOT NULL,
              phone_id BLOB NOT NULL,
              through_sequence INTEGER NOT NULL,
              updated_at_unix_ms INTEGER NOT NULL,
              PRIMARY KEY (scooter_id, phone_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS deliveries (
              scooter_id BLOB NOT NULL,
              phone_id BLOB NOT NULL,
              batch_id BLOB NOT NULL,
              first_sequence INTEGER NOT NULL,
              last_sequence INTEGER NOT NULL,
              delivered_at_unix_ms INTEGER NOT NULL,
              PRIMARY KEY (scooter_id, phone_id, batch_id)
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_deliveries_ceiling ON deliveries(scooter_id, phone_id, last_sequence)",
            """
            CREATE TABLE IF NOT EXISTS dedupe (
              scooter_id BLOB NOT NULL,
              phone_id BLOB NOT NULL,
              batch_id BLOB NOT NULL,
              first_sequence INTEGER NOT NULL,
              last_sequence INTEGER NOT NULL,
              kind INTEGER NOT NULL,
              envelope_version INTEGER NOT NULL,
              ciphertext_size INTEGER NOT NULL,
              ciphertext_sha256 TEXT NOT NULL,
              accepted_at_unix_ms INTEGER NOT NULL,
              last_expires_at_unix_ms INTEGER NOT NULL,
              PRIMARY KEY (scooter_id, phone_id, batch_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS stream_state (
              scooter_id BLOB NOT NULL,
              phone_id BLOB NOT NULL,
              highest_last_sequence INTEGER NOT NULL,
              PRIMARY KEY (scooter_id, phone_id)
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS gaps (
              scooter_id BLOB NOT NULL,
              phone_id BLOB NOT NULL,
              first_sequence INTEGER NOT NULL,
              last_sequence INTEGER NOT NULL,
              reason TEXT NOT NULL,
              created_at_unix_ms INTEGER NOT NULL,
              delivered INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY (scooter_id, phone_id, first_sequence, last_sequence, reason)
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_gaps_pending ON gaps(phone_id, delivered)",
            "CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
        )
        connection.createStatement().use { st -> statements.forEach { st.execute(it) } }
        connection.prepareStatement("INSERT OR IGNORE INTO meta(key, value) VALUES('schema_version', '1')").use { it.executeUpdate() }
    }

    // ---------------------------------------------------------------- batches

    fun storeBatch(
        scooterId: ByteString,
        phoneId: ByteString,
        batchId: ByteString,
        firstSequence: Long,
        lastSequence: Long,
        kind: Int,
        envelopeVersion: Int,
        ciphertext: ByteArray,
        authenticatedScooterId: ByteString,
        ttlMs: Long,
        perScooterQuotaBytes: Long,
        globalCapBytes: Long,
        maxBatchBytes: Int,
        nowMs: Long = clock(),
    ): StoreBatchResult = lock.withLock {
        checkOpen()
        if (batchId.isEmpty()) return@withLock StoreBatchResult.Malformed("batch_id is empty")
        if (phoneId.isEmpty()) return@withLock StoreBatchResult.Malformed("phone_id is empty")
        if (scooterId.isEmpty()) return@withLock StoreBatchResult.Malformed("scooter_id is empty")
        if (!scooterId.equals(authenticatedScooterId)) {
            return@withLock StoreBatchResult.Malformed("scooter_id does not match the authenticated scooter")
        }
        if (firstSequence < 1) return@withLock StoreBatchResult.Malformed("first_sequence must be >= 1")
        if (lastSequence < firstSequence) {
            return@withLock StoreBatchResult.Malformed("last_sequence must be >= first_sequence")
        }
        if (ciphertext.isEmpty()) return@withLock StoreBatchResult.Malformed("ciphertext is empty")
        if (ciphertext.size > maxBatchBytes) {
            return@withLock StoreBatchResult.TooLarge(ciphertext.size, maxBatchBytes)
        }
        if (!isPhoneRegisteredLocked(scooterId, phoneId)) {
            return@withLock StoreBatchResult.PhoneNotRegistered(phoneId)
        }

        val key = BatchKey(scooterId, phoneId, batchId)
        val digest = sha256Hex(ciphertext)
        val active = findBatchLocked(key)
        if (active != null) {
            val sameMetadata = active.firstSequence == firstSequence &&
                active.lastSequence == lastSequence &&
                active.kind == kind &&
                active.envelopeVersion == envelopeVersion &&
                active.ciphertextSize == ciphertext.size.toLong() &&
                active.ciphertextSha256 == digest
            return@withLock if (sameMetadata) {
                StoreBatchResult.Duplicate(active.acceptedAtUnixMs)
            } else {
                StoreBatchResult.Conflict("same (scooter_id, phone_id, batch_id) with different content or metadata")
            }
        }

        // Dedupe tombstones outlive ciphertext. They make retries idempotent
        // after an ack-release or TTL expiry (CONTRACT_SPEC B7/B11) and keep the
        // ordering rule from rejecting a byte-identical re-upload.
        val tombstone = findDedupeLocked(key)
        if (tombstone != null) {
            val sameMetadata = tombstone.firstSequence == firstSequence &&
                tombstone.lastSequence == lastSequence &&
                tombstone.kind == kind &&
                tombstone.envelopeVersion == envelopeVersion &&
                tombstone.ciphertextSize == ciphertext.size.toLong() &&
                tombstone.ciphertextSha256 == digest
            if (!sameMetadata) {
                return@withLock StoreBatchResult.Conflict(
                    "same (scooter_id, phone_id, batch_id) with different content or metadata",
                )
            }
            if (lastSequence <= ackViewLocked(scooterId, phoneId)) {
                return@withLock StoreBatchResult.Duplicate(tombstone.acceptedAtUnixMs)
            }
            val rematerialized = materializeLocked(
                key, firstSequence, lastSequence, kind, envelopeVersion, ciphertext, digest,
                tombstone.acceptedAtUnixMs, nowMs, ttlMs, perScooterQuotaBytes, globalCapBytes,
            )
            return@withLock when (rematerialized) {
                is StoreBatchResult.Stored -> StoreBatchResult.Duplicate(tombstone.acceptedAtUnixMs)
                else -> rematerialized
            }
        }

        val highest = highestLastSequenceLocked(scooterId, phoneId)
        if (firstSequence <= highest) {
            // Already covered by the relay ack view: accept as a no-op receipt
            // rather than treating a benign re-upload as a protocol regression.
            if (lastSequence <= ackViewLocked(scooterId, phoneId)) {
                inTransaction {
                    upsertDedupeLocked(
                        key, firstSequence, lastSequence, kind, envelopeVersion,
                        ciphertext.size.toLong(), digest, nowMs, nowMs + ttlMs,
                    )
                }
                return@withLock StoreBatchResult.Stored(nowMs)
            }
            return@withLock StoreBatchResult.OutOfOrder(
                "first_sequence $firstSequence is not above the highest accepted $highest",
            )
        }

        materializeLocked(
            key, firstSequence, lastSequence, kind, envelopeVersion, ciphertext, digest,
            nowMs, nowMs, ttlMs, perScooterQuotaBytes, globalCapBytes,
        )
    }

    private fun materializeLocked(
        key: BatchKey,
        firstSequence: Long,
        lastSequence: Long,
        kind: Int,
        envelopeVersion: Int,
        ciphertext: ByteArray,
        digest: String,
        acceptedAtUnixMs: Long,
        nowMs: Long,
        ttlMs: Long,
        perScooterQuotaBytes: Long,
        globalCapBytes: Long,
    ): StoreBatchResult {
        val scooterUsed = sumScooterBytesLocked(key.scooterId)
        if (scooterUsed + ciphertext.size > perScooterQuotaBytes) {
            return StoreBatchResult.QuotaExceeded(QuotaScope.SCOOTER, scooterUsed, perScooterQuotaBytes)
        }
        val globalUsed = sumGlobalBytesLocked()
        if (globalUsed + ciphertext.size > globalCapBytes) {
            return StoreBatchResult.QuotaExceeded(QuotaScope.GLOBAL, globalUsed, globalCapBytes)
        }

        val relativePath = ciphertextRelativePath(key)
        writeCiphertext(relativePath, ciphertext)
        val expiresAt = nowMs + ttlMs
        try {
            inTransaction {
                insertBatchLocked(
                    key, firstSequence, lastSequence, kind, envelopeVersion,
                    ciphertext.size.toLong(), relativePath, digest, acceptedAtUnixMs, expiresAt,
                )
                upsertDedupeLocked(
                    key, firstSequence, lastSequence, kind, envelopeVersion,
                    ciphertext.size.toLong(), digest, acceptedAtUnixMs, expiresAt,
                )
                upsertStreamStateLocked(key.scooterId, key.phoneId, lastSequence)
            }
        } catch (t: Throwable) {
            deleteCiphertextQuietly(relativePath)
            throw t
        }
        return StoreBatchResult.Stored(acceptedAtUnixMs)
    }

    fun readCiphertext(batch: StoredBatch): ByteArray = lock.withLock {
        checkOpen()
        val path = resolve(batch.ciphertextPath)
        val bytes = Files.readAllBytes(path)
        val actual = sha256Hex(bytes)
        check(actual == batch.ciphertextSha256) {
            "ciphertext integrity check failed for batch ${batch.key.batchId.toHex().take(16)}"
        }
        bytes
    }

    fun pendingBatches(
        scooterId: ByteString,
        phoneId: ByteString,
        afterSequence: Long,
        nowMs: Long = clock(),
    ): List<StoredBatch> = lock.withLock {
        checkOpen()
        val sql = """
            SELECT scooter_id, phone_id, batch_id, first_sequence, last_sequence, kind,
                   envelope_version, ciphertext_size, ciphertext_path, ciphertext_sha256,
                   accepted_at_unix_ms, expires_at_unix_ms
              FROM batches
             WHERE scooter_id = ? AND phone_id = ? AND last_sequence > ? AND expires_at_unix_ms > ?
             ORDER BY first_sequence ASC
        """
        connection.prepareStatement(sql).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.setLong(3, afterSequence)
            ps.setLong(4, nowMs)
            ps.executeQuery().use { rs ->
                val out = ArrayList<StoredBatch>()
                while (rs.next()) out += readBatch(rs)
                out
            }
        }
    }

    fun recordDelivered(batch: StoredBatch, nowMs: Long = clock()): Unit = lock.withLock {
        checkOpen()
        recordDeliveredLocked(batch, nowMs)
    }

    /**
     * Runs [block] while holding the same lock that serializes [recordAck].
     *
     * The delivery path uses this to enqueue a frame and write its delivery
     * ledger row as one step. Otherwise a fast phone ack could be validated
     * against a ledger that does not yet contain the batch the phone just
     * received, and a legitimate ack would be rejected as `invalid_ack`
     * (CONTRACT_SPEC C4).
     *
     * [block] runs while the store is locked and must not block.
     */
    fun <T> withDeliveryOrdering(block: () -> T): T = lock.withLock {
        checkOpen()
        block()
    }

    private fun recordDeliveredLocked(batch: StoredBatch, nowMs: Long) {
        connection.prepareStatement(
            """
            INSERT INTO deliveries(scooter_id, phone_id, batch_id, first_sequence, last_sequence, delivered_at_unix_ms)
            VALUES(?,?,?,?,?,?)
            ON CONFLICT(scooter_id, phone_id, batch_id) DO UPDATE SET
              first_sequence = excluded.first_sequence,
              last_sequence = excluded.last_sequence,
              delivered_at_unix_ms = excluded.delivered_at_unix_ms
            """,
        ).use { ps ->
            ps.setBytes(1, batch.key.scooterId.toByteArray())
            ps.setBytes(2, batch.key.phoneId.toByteArray())
            ps.setBytes(3, batch.key.batchId.toByteArray())
            ps.setLong(4, batch.firstSequence)
            ps.setLong(5, batch.lastSequence)
            ps.setLong(6, nowMs)
            ps.executeUpdate()
        }
    }

    fun deliveryCeiling(scooterId: ByteString, phoneId: ByteString): Long = lock.withLock {
        checkOpen()
        deliveryCeilingLocked(scooterId, phoneId)
    }

    // ------------------------------------------------------------------ acks

    fun ackView(scooterId: ByteString, phoneId: ByteString): Long = lock.withLock {
        checkOpen()
        ackViewLocked(scooterId, phoneId)
    }

    fun recordAck(
        scooterId: ByteString,
        phoneId: ByteString,
        throughSequence: Long,
        nowMs: Long = clock(),
    ): AckResult = lock.withLock {
        checkOpen()
        val phone = findPhoneLocked(scooterId, phoneId)
            ?: return@withLock AckResult.NotRegistered
        if (phone.revoked) return@withLock AckResult.NotRegistered
        if (throughSequence < 0) {
            return@withLock AckResult.Invalid(0, "through_sequence must be >= 0")
        }
        val current = ackViewLocked(scooterId, phoneId)
        if (throughSequence <= current) return@withLock AckResult.Stale(current)
        val ceiling = deliveryCeilingLocked(scooterId, phoneId)
        if (throughSequence > ceiling) {
            return@withLock AckResult.Invalid(
                ceiling,
                "through_sequence $throughSequence exceeds the delivered ceiling $ceiling",
            )
        }
        val released = inTransaction {
            connection.prepareStatement(
                """
                INSERT INTO acks(scooter_id, phone_id, through_sequence, updated_at_unix_ms)
                VALUES(?,?,?,?)
                ON CONFLICT(scooter_id, phone_id) DO UPDATE SET
                  through_sequence = excluded.through_sequence,
                  updated_at_unix_ms = excluded.updated_at_unix_ms
                """,
            ).use { ps ->
                ps.setBytes(1, scooterId.toByteArray())
                ps.setBytes(2, phoneId.toByteArray())
                ps.setLong(3, throughSequence)
                ps.setLong(4, nowMs)
                ps.executeUpdate()
            }
            releaseAcknowledgedLocked(scooterId, phoneId, throughSequence)
        }
        for (batch in released) deleteCiphertextQuietly(batch.ciphertextPath)
        AckResult.Accepted(throughSequence, released.size)
    }

    // -------------------------------------------------------- phone registry

    fun registerPhone(
        scooterId: ByteString,
        phoneId: ByteString,
        identityPublicKey: ByteString,
        nowMs: Long = clock(),
    ): RegistrationOutcome = lock.withLock {
        checkOpen()
        if (scooterId.isEmpty()) return@withLock RegistrationOutcome(phoneId, false, "batch_malformed")
        if (phoneId.isEmpty()) return@withLock RegistrationOutcome(phoneId, false, "batch_malformed")
        val existing = findPhoneLocked(scooterId, phoneId)
        if (existing != null && !existing.revoked) {
            return@withLock if (existing.identityPublicKey == identityPublicKey) {
                RegistrationOutcome(phoneId, true, "")
            } else {
                // Re-keying needs an authenticated rotation or a revoke + re-pair.
                RegistrationOutcome(phoneId, false, "identity_mismatch")
            }
        }
        connection.prepareStatement(
            """
            INSERT INTO phones(scooter_id, phone_id, identity_public_key, registered_at_unix_ms, revoked)
            VALUES(?,?,?,?,0)
            ON CONFLICT(scooter_id, phone_id) DO UPDATE SET
              identity_public_key = excluded.identity_public_key,
              registered_at_unix_ms = excluded.registered_at_unix_ms,
              revoked = 0
            """,
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.setBytes(3, identityPublicKey.toByteArray())
            ps.setLong(4, nowMs)
            ps.executeUpdate()
        }
        RegistrationOutcome(phoneId, true, "")
    }

    fun revokePhone(
        scooterId: ByteString,
        phoneId: ByteString,
        nowMs: Long = clock(),
    ): RegistrationOutcome = lock.withLock {
        checkOpen()
        val existing = findPhoneLocked(scooterId, phoneId)
        if (existing == null) return@withLock RegistrationOutcome(phoneId, false, "phone_not_registered")
        inTransaction {
            connection.prepareStatement(
                "UPDATE phones SET revoked = 1, registered_at_unix_ms = ? WHERE scooter_id = ? AND phone_id = ?",
            ).use { ps ->
                ps.setLong(1, nowMs)
                ps.setBytes(2, scooterId.toByteArray())
                ps.setBytes(3, phoneId.toByteArray())
                ps.executeUpdate()
            }
            // CONTRACT_SPEC C7: a revoked phone leaves the set and its cursors are discarded.
            connection.prepareStatement("DELETE FROM acks WHERE scooter_id = ? AND phone_id = ?").use {
                it.setBytes(1, scooterId.toByteArray()); it.setBytes(2, phoneId.toByteArray()); it.executeUpdate()
            }
            connection.prepareStatement("DELETE FROM deliveries WHERE scooter_id = ? AND phone_id = ?").use {
                it.setBytes(1, scooterId.toByteArray()); it.setBytes(2, phoneId.toByteArray()); it.executeUpdate()
            }
        }
        RegistrationOutcome(phoneId, false, "phone_revoked")
    }

    fun findPhone(scooterId: ByteString, phoneId: ByteString): RegisteredPhone? = lock.withLock {
        checkOpen()
        findPhoneLocked(scooterId, phoneId)
    }

    fun isPhoneRegistered(phoneId: ByteString): Boolean = lock.withLock {
        checkOpen()
        connection.prepareStatement("SELECT 1 FROM phones WHERE phone_id = ? AND revoked = 0 LIMIT 1").use { ps ->
            ps.setBytes(1, phoneId.toByteArray())
            ps.executeQuery().use { it.next() }
        }
    }

    /**
     * Routing-registration check for one (scooter, phone) pair. Used by live
     * telemetry forwarding: a connected phone that is not registered (or is
     * revoked) for the authenticated scooter must not receive frames.
     */
    fun isPhoneRegistered(scooterId: ByteString, phoneId: ByteString): Boolean = lock.withLock {
        checkOpen()
        isPhoneRegisteredLocked(scooterId, phoneId)
    }

    fun registeredScooters(phoneId: ByteString): List<ByteString> = lock.withLock {
        checkOpen()
        connection.prepareStatement("SELECT scooter_id FROM phones WHERE phone_id = ? AND revoked = 0 ORDER BY scooter_id").use { ps ->
            ps.setBytes(1, phoneId.toByteArray())
            ps.executeQuery().use { rs ->
                val out = ArrayList<ByteString>()
                while (rs.next()) out += ByteString.copyFrom(rs.getBytes(1))
                out
            }
        }
    }

    fun listPhones(scooterId: ByteString): List<RegisteredPhone> = lock.withLock {
        checkOpen()
        connection.prepareStatement(
            "SELECT scooter_id, phone_id, identity_public_key, registered_at_unix_ms, revoked FROM phones WHERE scooter_id = ? ORDER BY phone_id",
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.executeQuery().use { rs ->
                val out = ArrayList<RegisteredPhone>()
                while (rs.next()) out += readPhone(rs)
                out
            }
        }
    }

    // ------------------------------------------------------------------ gaps

    fun pendingGaps(scooterId: ByteString, phoneId: ByteString): List<PendingGap> = lock.withLock {
        checkOpen()
        connection.prepareStatement(
            """
            SELECT scooter_id, phone_id, first_sequence, last_sequence, reason, created_at_unix_ms
              FROM gaps
             WHERE scooter_id = ? AND phone_id = ? AND delivered = 0
             ORDER BY first_sequence ASC
            """,
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.executeQuery().use { rs ->
                val out = ArrayList<PendingGap>()
                while (rs.next()) {
                    out += PendingGap(
                        ByteString.copyFrom(rs.getBytes("scooter_id")),
                        ByteString.copyFrom(rs.getBytes("phone_id")),
                        rs.getLong("first_sequence"),
                        rs.getLong("last_sequence"),
                        rs.getString("reason"),
                        rs.getLong("created_at_unix_ms"),
                    )
                }
                out
            }
        }
    }

    fun markGapDelivered(gap: PendingGap): Unit = lock.withLock {
        checkOpen()
        connection.prepareStatement(
            "UPDATE gaps SET delivered = 1 WHERE scooter_id = ? AND phone_id = ? AND first_sequence = ? AND last_sequence = ? AND reason = ?",
        ).use { ps ->
            ps.setBytes(1, gap.scooterId.toByteArray())
            ps.setBytes(2, gap.phoneId.toByteArray())
            ps.setLong(3, gap.firstSequence)
            ps.setLong(4, gap.lastSequence)
            ps.setString(5, gap.reason)
            ps.executeUpdate()
        }
    }

    // ------------------------------------------------------- expiry recovery

    fun expire(nowMs: Long = clock()): ExpireResult = lock.withLock {
        checkOpen()
        expireLocked(nowMs)
    }

    private fun expireLocked(nowMs: Long): ExpireResult {
        val expired = selectExpiredLocked(nowMs)
        if (expired.isEmpty()) return ExpireResult(0, 0)
        inTransaction {
            for (batch in expired) {
                insertGapLocked(
                    batch.key.scooterId, batch.key.phoneId,
                    batch.firstSequence, batch.lastSequence,
                    GAP_REASON_TTL_EXPIRED, nowMs,
                )
                deleteBatchRowLocked(batch.key)
            }
        }
        var bytes = 0L
        for (batch in expired) {
            bytes += batch.ciphertextSize
            deleteCiphertextQuietly(batch.ciphertextPath)
        }
        log.info("expired {} batches ({} ciphertext bytes); advisory gaps recorded", expired.size, bytes)
        return ExpireResult(expired.size, bytes)
    }

    /**
     * Startup recovery: clears temp files, expires due batches, deletes orphan
     * ciphertext files, and quarantines metadata whose ciphertext is missing.
     */
    fun recover(nowMs: Long = clock()): RecoveryReport = lock.withLock {
        checkOpen()
        Files.newDirectoryStream(tmpDir).use { entries -> entries.forEach { Files.deleteIfExists(it) } }

        val expiry = expireLocked(nowMs)

        val rows = selectAllBatchesLocked()
        val referenced: Set<Path> = rows.map { resolve(it.ciphertextPath).toAbsolutePath().normalize() }.toSet()

        var orphans = 0
        val files = ArrayList<Path>()
        val stream = Files.walk(ciphertextDir)
        try {
            stream.filter { Files.isRegularFile(it) }.forEach { files.add(it) }
        } finally {
            stream.close()
        }
        for (file in files) {
            if (file.toAbsolutePath().normalize() !in referenced) {
                if (Files.deleteIfExists(file)) orphans++
            }
        }

        var missing = 0
        for (batch in rows) {
            if (!Files.isRegularFile(resolve(batch.ciphertextPath))) {
                inTransaction {
                    insertGapLocked(
                        batch.key.scooterId, batch.key.phoneId,
                        batch.firstSequence, batch.lastSequence,
                        GAP_REASON_NOT_RECEIVED, nowMs,
                    )
                    deleteBatchRowLocked(batch.key)
                }
                missing++
            }
        }

        connection.createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") }
        if (orphans > 0 || missing > 0 || expiry.expiredBatches > 0) {
            log.info(
                "recovery: {} orphan ciphertexts deleted, {} metadata rows without ciphertext, {} expired batches",
                orphans, missing, expiry.expiredBatches,
            )
        }
        return RecoveryReport(orphans, missing, expiry.expiredBatches, expiry.expiredBytes)
    }

    fun metrics(): StoreMetrics = lock.withLock {
        checkOpen()
        var batchCount = 0L
        var bytes = 0L
        connection.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*), COALESCE(SUM(ciphertext_size), 0) FROM batches").use { rs ->
                if (rs.next()) { batchCount = rs.getLong(1); bytes = rs.getLong(2) }
            }
        }
        fun count(sql: String): Long = connection.createStatement().use { st ->
            st.executeQuery(sql).use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }
        StoreMetrics(
            batchCount = batchCount,
            ciphertextBytes = bytes,
            registeredPhones = count("SELECT COUNT(*) FROM phones WHERE revoked = 0"),
            pendingGaps = count("SELECT COUNT(*) FROM gaps WHERE delivered = 0"),
            ackRows = count("SELECT COUNT(*) FROM acks"),
        )
    }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            runCatching { connection.createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") } }
            connection.close()
        }
    }

    // --------------------------------------------------------------- internals

    private fun checkOpen() {
        check(!closed) { "store is closed" }
    }

    private fun <T> inTransaction(block: () -> T): T {
        connection.autoCommit = false
        try {
            val result = block()
            connection.commit()
            return result
        } catch (t: Throwable) {
            runCatching { connection.rollback() }
            throw t
        } finally {
            connection.autoCommit = true
        }
    }

    private fun findBatchLocked(key: BatchKey): StoredBatch? {
        connection.prepareStatement(
            """
            SELECT scooter_id, phone_id, batch_id, first_sequence, last_sequence, kind,
                   envelope_version, ciphertext_size, ciphertext_path, ciphertext_sha256,
                   accepted_at_unix_ms, expires_at_unix_ms
              FROM batches WHERE scooter_id = ? AND phone_id = ? AND batch_id = ?
            """,
        ).use { ps ->
            ps.setBytes(1, key.scooterId.toByteArray())
            ps.setBytes(2, key.phoneId.toByteArray())
            ps.setBytes(3, key.batchId.toByteArray())
            ps.executeQuery().use { rs -> return if (rs.next()) readBatch(rs) else null }
        }
    }

    private fun findDedupeLocked(key: BatchKey): DedupeRecord? {
        connection.prepareStatement(
            """
            SELECT first_sequence, last_sequence, kind, envelope_version, ciphertext_size,
                   ciphertext_sha256, accepted_at_unix_ms
              FROM dedupe WHERE scooter_id = ? AND phone_id = ? AND batch_id = ?
            """,
        ).use { ps ->
            ps.setBytes(1, key.scooterId.toByteArray())
            ps.setBytes(2, key.phoneId.toByteArray())
            ps.setBytes(3, key.batchId.toByteArray())
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                return DedupeRecord(
                    firstSequence = rs.getLong("first_sequence"),
                    lastSequence = rs.getLong("last_sequence"),
                    kind = rs.getInt("kind"),
                    envelopeVersion = rs.getInt("envelope_version"),
                    ciphertextSize = rs.getLong("ciphertext_size"),
                    ciphertextSha256 = rs.getString("ciphertext_sha256"),
                    acceptedAtUnixMs = rs.getLong("accepted_at_unix_ms"),
                )
            }
        }
    }

    private fun upsertDedupeLocked(
        key: BatchKey,
        firstSequence: Long,
        lastSequence: Long,
        kind: Int,
        envelopeVersion: Int,
        ciphertextSize: Long,
        ciphertextSha256: String,
        acceptedAtUnixMs: Long,
        expiresAtUnixMs: Long,
    ) {
        connection.prepareStatement(
            """
            INSERT INTO dedupe(
              scooter_id, phone_id, batch_id, first_sequence, last_sequence, kind,
              envelope_version, ciphertext_size, ciphertext_sha256, accepted_at_unix_ms,
              last_expires_at_unix_ms)
            VALUES(?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(scooter_id, phone_id, batch_id) DO UPDATE SET
              last_expires_at_unix_ms = MAX(last_expires_at_unix_ms, excluded.last_expires_at_unix_ms)
            """,
        ).use { ps ->
            ps.setBytes(1, key.scooterId.toByteArray())
            ps.setBytes(2, key.phoneId.toByteArray())
            ps.setBytes(3, key.batchId.toByteArray())
            ps.setLong(4, firstSequence)
            ps.setLong(5, lastSequence)
            ps.setInt(6, kind)
            ps.setInt(7, envelopeVersion)
            ps.setLong(8, ciphertextSize)
            ps.setString(9, ciphertextSha256)
            ps.setLong(10, acceptedAtUnixMs)
            ps.setLong(11, expiresAtUnixMs)
            ps.executeUpdate()
        }
    }

    private fun selectExpiredLocked(nowMs: Long): List<StoredBatch> {
        connection.prepareStatement(
            """
            SELECT scooter_id, phone_id, batch_id, first_sequence, last_sequence, kind,
                   envelope_version, ciphertext_size, ciphertext_path, ciphertext_sha256,
                   accepted_at_unix_ms, expires_at_unix_ms
              FROM batches WHERE expires_at_unix_ms <= ? ORDER BY expires_at_unix_ms ASC
            """,
        ).use { ps ->
            ps.setLong(1, nowMs)
            ps.executeQuery().use { rs ->
                val out = ArrayList<StoredBatch>()
                while (rs.next()) out += readBatch(rs)
                return out
            }
        }
    }

    private fun selectAllBatchesLocked(): List<StoredBatch> {
        connection.createStatement().use { st ->
            st.executeQuery(
                """
                SELECT scooter_id, phone_id, batch_id, first_sequence, last_sequence, kind,
                       envelope_version, ciphertext_size, ciphertext_path, ciphertext_sha256,
                       accepted_at_unix_ms, expires_at_unix_ms
                  FROM batches ORDER BY accepted_at_unix_ms ASC
                """,
            ).use { rs ->
                val out = ArrayList<StoredBatch>()
                while (rs.next()) out += readBatch(rs)
                return out
            }
        }
    }

    private fun readBatch(rs: ResultSet): StoredBatch = StoredBatch(
        key = BatchKey(
            ByteString.copyFrom(rs.getBytes("scooter_id")),
            ByteString.copyFrom(rs.getBytes("phone_id")),
            ByteString.copyFrom(rs.getBytes("batch_id")),
        ),
        firstSequence = rs.getLong("first_sequence"),
        lastSequence = rs.getLong("last_sequence"),
        kind = rs.getInt("kind"),
        envelopeVersion = rs.getInt("envelope_version"),
        ciphertextSize = rs.getLong("ciphertext_size"),
        ciphertextPath = rs.getString("ciphertext_path"),
        ciphertextSha256 = rs.getString("ciphertext_sha256"),
        acceptedAtUnixMs = rs.getLong("accepted_at_unix_ms"),
        expiresAtUnixMs = rs.getLong("expires_at_unix_ms"),
    )

    private fun insertBatchLocked(
        key: BatchKey,
        firstSequence: Long,
        lastSequence: Long,
        kind: Int,
        envelopeVersion: Int,
        ciphertextSize: Long,
        ciphertextPath: String,
        ciphertextSha256: String,
        acceptedAtUnixMs: Long,
        expiresAtUnixMs: Long,
    ) {
        connection.prepareStatement(
            """
            INSERT INTO batches(
              scooter_id, phone_id, batch_id, first_sequence, last_sequence, kind,
              envelope_version, ciphertext_size, ciphertext_path, ciphertext_sha256,
              accepted_at_unix_ms, expires_at_unix_ms)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            """,
        ).use { ps ->
            ps.setBytes(1, key.scooterId.toByteArray())
            ps.setBytes(2, key.phoneId.toByteArray())
            ps.setBytes(3, key.batchId.toByteArray())
            ps.setLong(4, firstSequence)
            ps.setLong(5, lastSequence)
            ps.setInt(6, kind)
            ps.setInt(7, envelopeVersion)
            ps.setLong(8, ciphertextSize)
            ps.setString(9, ciphertextPath)
            ps.setString(10, ciphertextSha256)
            ps.setLong(11, acceptedAtUnixMs)
            ps.setLong(12, expiresAtUnixMs)
            ps.executeUpdate()
        }
    }

    private fun deleteBatchRowLocked(key: BatchKey) {
        connection.prepareStatement(
            "DELETE FROM batches WHERE scooter_id = ? AND phone_id = ? AND batch_id = ?",
        ).use { ps ->
            ps.setBytes(1, key.scooterId.toByteArray())
            ps.setBytes(2, key.phoneId.toByteArray())
            ps.setBytes(3, key.batchId.toByteArray())
            ps.executeUpdate()
        }
    }

    private fun upsertStreamStateLocked(scooterId: ByteString, phoneId: ByteString, lastSequence: Long) {
        connection.prepareStatement(
            """
            INSERT INTO stream_state(scooter_id, phone_id, highest_last_sequence) VALUES(?,?,?)
            ON CONFLICT(scooter_id, phone_id) DO UPDATE SET
              highest_last_sequence = MAX(highest_last_sequence, excluded.highest_last_sequence)
            """,
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.setLong(3, lastSequence)
            ps.executeUpdate()
        }
    }

    private fun highestLastSequenceLocked(scooterId: ByteString, phoneId: ByteString): Long {
        connection.prepareStatement(
            "SELECT highest_last_sequence FROM stream_state WHERE scooter_id = ? AND phone_id = ?",
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.executeQuery().use { rs -> return if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    private fun sumScooterBytesLocked(scooterId: ByteString): Long {
        connection.prepareStatement(
            "SELECT COALESCE(SUM(ciphertext_size), 0) FROM batches WHERE scooter_id = ?",
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.executeQuery().use { rs -> return if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    private fun sumGlobalBytesLocked(): Long {
        connection.createStatement().use { st ->
            st.executeQuery("SELECT COALESCE(SUM(ciphertext_size), 0) FROM batches").use { rs ->
                return if (rs.next()) rs.getLong(1) else 0L
            }
        }
    }

    private fun findPhoneLocked(scooterId: ByteString, phoneId: ByteString): RegisteredPhone? {
        connection.prepareStatement(
            "SELECT scooter_id, phone_id, identity_public_key, registered_at_unix_ms, revoked FROM phones WHERE scooter_id = ? AND phone_id = ?",
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.executeQuery().use { rs -> return if (rs.next()) readPhone(rs) else null }
        }
    }

    private fun readPhone(rs: ResultSet): RegisteredPhone = RegisteredPhone(
        scooterId = ByteString.copyFrom(rs.getBytes("scooter_id")),
        phoneId = ByteString.copyFrom(rs.getBytes("phone_id")),
        identityPublicKey = ByteString.copyFrom(rs.getBytes("identity_public_key")),
        registeredAtUnixMs = rs.getLong("registered_at_unix_ms"),
        revoked = rs.getInt("revoked") != 0,
    )

    private fun isPhoneRegisteredLocked(scooterId: ByteString, phoneId: ByteString): Boolean {
        connection.prepareStatement(
            "SELECT 1 FROM phones WHERE scooter_id = ? AND phone_id = ? AND revoked = 0 LIMIT 1",
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.executeQuery().use { return it.next() }
        }
    }

    private fun ackViewLocked(scooterId: ByteString, phoneId: ByteString): Long {
        connection.prepareStatement(
            "SELECT through_sequence FROM acks WHERE scooter_id = ? AND phone_id = ?",
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.executeQuery().use { rs -> return if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    private fun deliveryCeilingLocked(scooterId: ByteString, phoneId: ByteString): Long {
        connection.prepareStatement(
            "SELECT COALESCE(MAX(last_sequence), 0) FROM deliveries WHERE scooter_id = ? AND phone_id = ?",
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.executeQuery().use { rs -> return if (rs.next()) rs.getLong(1) else 0L }
        }
    }

    private fun releaseAcknowledgedLocked(
        scooterId: ByteString,
        phoneId: ByteString,
        throughSequence: Long,
    ): List<StoredBatch> {
        val released = ArrayList<StoredBatch>()
        connection.prepareStatement(
            """
            SELECT scooter_id, phone_id, batch_id, first_sequence, last_sequence, kind,
                   envelope_version, ciphertext_size, ciphertext_path, ciphertext_sha256,
                   accepted_at_unix_ms, expires_at_unix_ms
              FROM batches WHERE scooter_id = ? AND phone_id = ? AND last_sequence <= ?
             ORDER BY first_sequence ASC
            """,
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.setLong(3, throughSequence)
            ps.executeQuery().use { rs -> while (rs.next()) released += readBatch(rs) }
        }
        for (batch in released) deleteBatchRowLocked(batch.key)
        connection.prepareStatement(
            "DELETE FROM deliveries WHERE scooter_id = ? AND phone_id = ? AND last_sequence <= ?",
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.setLong(3, throughSequence)
            ps.executeUpdate()
        }
        connection.prepareStatement(
            "DELETE FROM gaps WHERE scooter_id = ? AND phone_id = ? AND last_sequence <= ?",
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.setLong(3, throughSequence)
            ps.executeUpdate()
        }
        return released
    }

    private fun insertGapLocked(
        scooterId: ByteString,
        phoneId: ByteString,
        firstSequence: Long,
        lastSequence: Long,
        reason: String,
        nowMs: Long,
    ) {
        connection.prepareStatement(
            """
            INSERT INTO gaps(scooter_id, phone_id, first_sequence, last_sequence, reason, created_at_unix_ms, delivered)
            VALUES(?,?,?,?,?,?,0)
            ON CONFLICT(scooter_id, phone_id, first_sequence, last_sequence, reason) DO UPDATE SET
              created_at_unix_ms = excluded.created_at_unix_ms,
              delivered = 0
            """,
        ).use { ps ->
            ps.setBytes(1, scooterId.toByteArray())
            ps.setBytes(2, phoneId.toByteArray())
            ps.setLong(3, firstSequence)
            ps.setLong(4, lastSequence)
            ps.setString(5, reason)
            ps.setLong(6, nowMs)
            ps.executeUpdate()
        }
    }

    private fun ciphertextRelativePath(key: BatchKey): String {
        val digest = sha256(
            key.scooterId.toByteArray(),
            key.phoneId.toByteArray(),
            key.batchId.toByteArray(),
        ).toHex()
        return "ciphertext/${digest.substring(0, 2)}/$digest.bin"
    }

    private fun resolve(relative: String): Path {
        val base = dataDir.toAbsolutePath().normalize()
        val resolved = base.resolve(relative).normalize()
        require(resolved.startsWith(base)) { "ciphertext path escapes the data directory" }
        return resolved
    }

    private fun writeCiphertext(relativePath: String, bytes: ByteArray) {
        val target = resolve(relativePath)
        Files.createDirectories(target.parent)
        val temp = tmpDir.resolve("ct-${UUID.randomUUID()}.tmp")
        try {
            FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            // Atomic move: the metadata row is only committed afterwards, so a
            // crash can leave an orphan (cleaned at startup) but never a row
            // pointing at a partial file.
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            fsyncDirectory(target.parent)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun deleteCiphertextQuietly(relativePath: String) {
        runCatching { Files.deleteIfExists(resolve(relativePath)) }
            .onFailure { log.warn("could not delete ciphertext file {}: {}", relativePath, it.message) }
    }

    /** Best-effort directory fsync so the rename itself survives a power loss. */
    private fun fsyncDirectory(dir: Path) {
        try {
            FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Exception) {
            // Not supported on every platform (notably Windows); the rename is
            // still atomic there and recovery handles leftovers.
        }
    }

    companion object {
        const val GAP_REASON_TTL_EXPIRED = "relay_ttl_expired"
        const val GAP_REASON_NOT_RECEIVED = "relay_not_received"
    }
}

private data class DedupeRecord(
    val firstSequence: Long,
    val lastSequence: Long,
    val kind: Int,
    val envelopeVersion: Int,
    val ciphertextSize: Long,
    val ciphertextSha256: String,
    val acceptedAtUnixMs: Long,
)
