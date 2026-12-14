package com.olaha.relay.storage

import com.google.protobuf.ByteString
import com.olaha.relay.bytes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class SqliteRelayStoreTest {

    private lateinit var dir: Path
    private lateinit var store: SqliteRelayStore

    private val scooter: ByteString = bytes(1, 2, 3)
    private val phone: ByteString = bytes(4, 5, 6)
    private val phone2: ByteString = bytes(7, 8, 9)
    private val identity: ByteString = bytes("identity")
    private val batchId: ByteString = bytes(0xde, 0xad)

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("relay-store-test-")
        store = SqliteRelayStore(dir) { NOW }
        store.registerPhone(scooter, phone, identity, NOW)
    }

    @After
    fun tearDown() {
        store.close()
    }

    @Test
    fun storesCiphertextByteExactlyAndDeduplicates() {
        val ciphertext = ByteArray(256) { (255 - it).toByte() }
        val first = put(ciphertext)
        assertTrue(first is StoreBatchResult.Stored)
        val accepted = (first as StoreBatchResult.Stored).acceptedAtUnixMs

        val pending = store.pendingBatches(scooter, phone, 0, NOW)
        assertEquals(1, pending.size)
        assertArrayEquals(ciphertext, store.readCiphertext(pending.single()))

        val retry = put(ciphertext)
        assertEquals(StoreBatchResult.Duplicate(accepted), retry)
        assertEquals(1L, store.metrics().batchCount)
    }

    @Test
    fun sameBatchIdWithDifferentBytesIsAConflictAndIsNotReplaced() {
        val original = ByteArray(16) { 1 }
        put(original)
        val conflict = put(ByteArray(16) { 2 })
        assertTrue(conflict is StoreBatchResult.Conflict)

        val pending = store.pendingBatches(scooter, phone, 0, NOW)
        assertArrayEquals(original, store.readCiphertext(pending.single()))
    }

    @Test
    fun quotaRejectsNewBatchWithoutEvicting(): Unit {
        val result = store.storeBatch(
            scooterId = scooter, phoneId = phone, batchId = batchId,
            firstSequence = 1, lastSequence = 5, kind = 1, envelopeVersion = 1,
            ciphertext = ByteArray(80), authenticatedScooterId = scooter,
            ttlMs = TTL, perScooterQuotaBytes = 100, globalCapBytes = 1_000_000,
            maxBatchBytes = 1024, nowMs = NOW,
        )
        assertTrue(result is StoreBatchResult.Stored)

        val rejected = store.storeBatch(
            scooterId = scooter, phoneId = phone, batchId = bytes(0xbe, 0xef),
            firstSequence = 6, lastSequence = 10, kind = 1, envelopeVersion = 1,
            ciphertext = ByteArray(80), authenticatedScooterId = scooter,
            ttlMs = TTL, perScooterQuotaBytes = 100, globalCapBytes = 1_000_000,
            maxBatchBytes = 1024, nowMs = NOW,
        )
        val quota = rejected as StoreBatchResult.QuotaExceeded
        assertEquals(QuotaScope.SCOOTER, quota.scope)
        assertEquals(1L, store.metrics().batchCount)
    }

    @Test
    fun regressingSequenceRangeIsOutOfOrder() {
        put(ByteArray(4), first = 1, last = 5, batchId = bytes(1))
        val result = put(ByteArray(4), first = 3, last = 7, batchId = bytes(2))
        assertTrue(result is StoreBatchResult.OutOfOrder)
    }

    @Test
    fun ackIsMonotonicAndBoundedThenReleasesCiphertext() {
        put(ByteArray(4), first = 1, last = 5)
        val batch = store.pendingBatches(scooter, phone, 0, NOW).single()
        store.recordDelivered(batch, NOW)

        val accepted = store.recordAck(scooter, phone, 5, NOW) as AckResult.Accepted
        assertEquals(1, accepted.releasedBatches)
        assertTrue(store.pendingBatches(scooter, phone, 0, NOW).isEmpty())
        assertFalse(Files.exists(dir.resolve(batch.ciphertextPath)))

        assertEquals(AckResult.Stale(5), store.recordAck(scooter, phone, 5, NOW))
        assertTrue(store.recordAck(scooter, phone, 6, NOW) is AckResult.Invalid)
    }

    @Test
    fun ackBeyondDeliveredEvidenceIsInvalid() {
        put(ByteArray(4), first = 1, last = 5)
        val result = store.recordAck(scooter, phone, 5, NOW)
        assertTrue(result is AckResult.Invalid)
        assertEquals(0L, store.ackView(scooter, phone))
    }

    @Test
    fun ackForUnregisteredPhoneIsRejected() {
        val result = store.recordAck(scooter, phone2, 1, NOW)
        assertEquals(AckResult.NotRegistered, result)
    }

    @Test
    fun expiryDeletesCiphertextAndCreatesAdvisoryGap() {
        put(ByteArray(8), first = 10, last = 20, ttlMs = 100)
        val batch = store.pendingBatches(scooter, phone, 0, NOW).single()

        val expired = store.expire(NOW + 101)
        assertEquals(1, expired.expiredBatches)

        assertFalse(Files.exists(dir.resolve(batch.ciphertextPath)))
        val gaps = store.pendingGaps(scooter, phone)
        assertEquals(1, gaps.size)
        assertEquals("relay_ttl_expired", gaps.single().reason)
        assertEquals(10L, gaps.single().firstSequence)
        assertEquals(20L, gaps.single().lastSequence)
    }

    @Test
    fun reuploadAfterExpiryRematerializesWithOriginalAcceptance() {
        val ciphertext = ByteArray(12) { it.toByte() }
        val first = put(ciphertext, first = 1, last = 5, ttlMs = 100) as StoreBatchResult.Stored
        store.expire(NOW + 101)
        assertTrue(store.pendingBatches(scooter, phone, 0, NOW + 102).isEmpty())

        val reuploaded = put(ciphertext, first = 1, last = 5, now = NOW + 200)
        assertEquals(StoreBatchResult.Duplicate(first.acceptedAtUnixMs), reuploaded)
        val pending = store.pendingBatches(scooter, phone, 0, NOW + 200)
        assertEquals(1, pending.size)
        assertArrayEquals(ciphertext, store.readCiphertext(pending.single()))
    }

    @Test
    fun recoveryDeletesOrphansAndQuarantinesMissingCiphertext() {
        put(ByteArray(4), first = 1, last = 5, batchId = bytes(1))
        put(ByteArray(4), first = 6, last = 9, batchId = bytes(2))
        val pending = store.pendingBatches(scooter, phone, 0, NOW)
        assertEquals(2, pending.size)

        val orphan = dir.resolve("ciphertext/ff/orphan.bin")
        Files.createDirectories(orphan.parent)
        Files.write(orphan, byteArrayOf(1, 2, 3))
        Files.delete(dir.resolve(pending.first().ciphertextPath))

        store.close()
        store = SqliteRelayStore(dir) { NOW }
        val report = store.recover()

        assertEquals(1, report.orphanCiphertextsDeleted)
        assertEquals(1, report.missingCiphertexts)
        assertFalse(Files.exists(orphan))
        assertEquals(1L, store.metrics().batchCount)
        assertEquals(1, store.pendingGaps(scooter, phone).size)
        assertNotNull(store.pendingGaps(scooter, phone).single().reason)
    }

    @Test
    fun registrationIsIdempotentAndRevocationDiscardsRoutingState() {
        val again = store.registerPhone(scooter, phone, identity, NOW)
        assertTrue(again.registered)

        val differentKey = store.registerPhone(scooter, phone, bytes("other"), NOW)
        assertFalse(differentKey.registered)
        assertEquals("identity_mismatch", differentKey.errorCode)

        val revoked = store.revokePhone(scooter, phone, NOW)
        assertEquals("phone_revoked", revoked.errorCode)
        assertFalse(revoked.registered)
        assertTrue(store.registeredScooters(phone).isEmpty())
        assertTrue(store.findPhone(scooter, phone)!!.revoked)

        val unknown = store.revokePhone(scooter, phone2, NOW)
        assertEquals("phone_not_registered", unknown.errorCode)
    }

    @Test
    fun globalCapRejectsAcrossScooters() {
        val scooter2 = bytes(9, 9, 9)
        store.registerPhone(scooter2, phone2, identity, NOW)

        val first = store.storeBatch(
            scooterId = scooter, phoneId = phone, batchId = bytes(1),
            firstSequence = 1, lastSequence = 5, kind = 1, envelopeVersion = 1,
            ciphertext = ByteArray(60), authenticatedScooterId = scooter,
            ttlMs = TTL, perScooterQuotaBytes = 1_000_000, globalCapBytes = 100,
            maxBatchBytes = 1024, nowMs = NOW,
        )
        assertTrue(first is StoreBatchResult.Stored)

        val second = store.storeBatch(
            scooterId = scooter2, phoneId = phone2, batchId = bytes(2),
            firstSequence = 1, lastSequence = 5, kind = 1, envelopeVersion = 1,
            ciphertext = ByteArray(60), authenticatedScooterId = scooter2,
            ttlMs = TTL, perScooterQuotaBytes = 1_000_000, globalCapBytes = 100,
            maxBatchBytes = 1024, nowMs = NOW,
        )
        val quota = second as StoreBatchResult.QuotaExceeded
        assertEquals(QuotaScope.GLOBAL, quota.scope)
        assertEquals(1L, store.metrics().batchCount)
    }

    @Test
    fun unregisteredPhoneCannotStore() {
        val result = store.storeBatch(
            scooterId = scooter, phoneId = phone2, batchId = batchId,
            firstSequence = 1, lastSequence = 5, kind = 1, envelopeVersion = 1,
            ciphertext = ByteArray(4), authenticatedScooterId = scooter,
            ttlMs = TTL, perScooterQuotaBytes = 1_000_000, globalCapBytes = 1_000_000,
            maxBatchBytes = 1024, nowMs = NOW,
        )
        assertTrue(result is StoreBatchResult.PhoneNotRegistered)
    }

    private fun put(
        ciphertext: ByteArray,
        first: Long = 1,
        last: Long = 5,
        batchId: ByteString = this.batchId,
        ttlMs: Long = TTL,
        now: Long = NOW,
    ): StoreBatchResult = store.storeBatch(
        scooterId = scooter, phoneId = phone, batchId = batchId,
        firstSequence = first, lastSequence = last, kind = 1, envelopeVersion = 1,
        ciphertext = ciphertext, authenticatedScooterId = scooter,
        ttlMs = ttlMs, perScooterQuotaBytes = 1_000_000, globalCapBytes = 10_000_000,
        maxBatchBytes = 1024 * 1024, nowMs = now,
    )

    private fun assertArrayEquals(expected: ByteArray, actual: ByteArray) {
        org.junit.Assert.assertArrayEquals(expected, actual)
    }

    companion object {
        private const val NOW = 1_000_000L
        private const val TTL = 60_000L
    }
}
