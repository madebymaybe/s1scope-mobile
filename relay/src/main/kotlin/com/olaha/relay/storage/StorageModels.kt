package com.olaha.relay.storage

import com.google.protobuf.ByteString

/** Deduplication key from CONTRACT_SPEC B7: (scooter_id, phone_id, batch_id). */
data class BatchKey(
    val scooterId: ByteString,
    val phoneId: ByteString,
    val batchId: ByteString,
)

/**
 * Metadata for one stored opaque batch. [ciphertextPath] is relative to the
 * relay data directory. Nothing here interprets the ciphertext.
 */
data class StoredBatch(
    val key: BatchKey,
    val firstSequence: Long,
    val lastSequence: Long,
    val kind: Int,
    val envelopeVersion: Int,
    val ciphertextSize: Long,
    val ciphertextPath: String,
    val ciphertextSha256: String,
    val acceptedAtUnixMs: Long,
    val expiresAtUnixMs: Long,
)

enum class QuotaScope { SCOOTER, GLOBAL }

sealed interface StoreBatchResult {
    data class Stored(val acceptedAtUnixMs: Long) : StoreBatchResult
    data class Duplicate(val acceptedAtUnixMs: Long) : StoreBatchResult
    data class Conflict(val reason: String) : StoreBatchResult
    data class QuotaExceeded(
        val scope: QuotaScope,
        val usedBytes: Long,
        val limitBytes: Long,
    ) : StoreBatchResult
    data class TooLarge(val size: Int, val limit: Int) : StoreBatchResult
    data class Malformed(val reason: String) : StoreBatchResult
    data class OutOfOrder(val reason: String) : StoreBatchResult
    data class PhoneNotRegistered(val phoneId: ByteString) : StoreBatchResult
}

data class RegistrationOutcome(
    val phoneId: ByteString,
    val registered: Boolean,
    val errorCode: String,
)

data class RegisteredPhone(
    val scooterId: ByteString,
    val phoneId: ByteString,
    val identityPublicKey: ByteString,
    val registeredAtUnixMs: Long,
    val revoked: Boolean,
)

sealed interface AckResult {
    data class Accepted(val throughSequence: Long, val releasedBatches: Int) : AckResult
    data class Stale(val current: Long) : AckResult
    data class Invalid(val deliveredCeiling: Long, val reason: String) : AckResult
    data object NotRegistered : AckResult
}

/** Advisory relay gap. Never asserts terminal loss (ADR-0004, CONTRACT_SPEC §6). */
data class PendingGap(
    val scooterId: ByteString,
    val phoneId: ByteString,
    val firstSequence: Long,
    val lastSequence: Long,
    val reason: String,
    val createdAtUnixMs: Long,
)

data class ExpireResult(val expiredBatches: Int, val expiredBytes: Long)

data class RecoveryReport(
    val orphanCiphertextsDeleted: Int,
    val missingCiphertexts: Int,
    val expiredBatches: Int,
    val expiredBytes: Long,
)

data class StoreMetrics(
    val batchCount: Long,
    val ciphertextBytes: Long,
    val registeredPhones: Long,
    val pendingGaps: Long,
    val ackRows: Long,
)
