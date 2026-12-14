package com.olaha.relay

import com.google.protobuf.ByteString
import com.olaha.relay.grpc.ERROR_CODE_KEY
import com.olaha.relay.grpc.RETRY_AFTER_MS_KEY
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class RelayIntegrationTest {

    private val scooterId = bytes(0x01, 0x02, 0x03, 0x04)
    private val phoneA = bytes(0x11, 0x12)
    private val phoneB = bytes(0x21, 0x22)
    private val batchId = bytes(0xa1, 0xa2, 0xa3)
    private val ciphertext = byteArrayOf(7, 6, 5, 4, 3, 2, 1)

    @Test
    fun uploadFetchAckRoundTrip(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            assertTrue(h.register(scooter, phoneA).registered)

            val batch = telemetry(scooterId, phoneA, batchId, 1, 5, ciphertext)
            val stored = scooter.upload(batch)
            assertEquals(batchId, stored.batchId)

            val phone = h.phoneStream()
            phone.openPhone(phoneA)
            val delivery = phone.await { it.hasBatch() }
            assertEquals(batchId, delivery.batch.batchId)
            assertEquals(scooterId, delivery.batch.scooterId)
            assertEquals(phoneA, delivery.batch.phoneId)
            assertEquals(1L, delivery.batch.firstSequence)
            assertEquals(5L, delivery.batch.lastSequence)
            assertArrayEquals(ciphertext, delivery.batch.ciphertext.toByteArray())

            phone.ack(scooterId, 5, bytes("opaque-ack"))
            val forwarded = scooter.await { it.hasPhoneStored() }.phoneStored
            assertEquals(phoneA, forwarded.phoneId)
            assertEquals(5L, forwarded.throughSequence)
            assertEquals(bytes("opaque-ack"), forwarded.ackAuthenticator)

            // The relay ack view released the ciphertext after the ack.
            assertTrue(h.store.pendingBatches(scooterId, phoneA, 0, System.currentTimeMillis()).isEmpty())
        }
    }

    @Test
    fun exactRetryIsIdempotent(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            h.register(scooter, phoneA)

            val batch = telemetry(scooterId, phoneA, batchId, 1, 3, ciphertext)
            val first = scooter.upload(batch)
            val retry = scooter.upload(batch)

            assertEquals(first.acceptedAtUnixMs, retry.acceptedAtUnixMs)
            assertEquals(1L, h.store.metrics().batchCount)
        }
    }

    @Test
    fun sameBatchIdWithDifferentBytesIsAConflict(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            h.register(scooter, phoneA)

            scooter.upload(telemetry(scooterId, phoneA, batchId, 1, 3, ciphertext))
            scooter.send(
                com.olaha.sync.v1.ScooterFrame.newBuilder()
                    .setBatch(telemetry(scooterId, phoneA, batchId, 1, 3, byteArrayOf(9, 9, 9)))
                    .build(),
            )

            val failure = scooter.expectFailure()
            assertTrue(failure is StatusException)
            val status = failure as StatusException
            assertEquals(Status.Code.ABORTED, status.status.code)
            assertEquals("batch_conflict", status.trailers?.get(ERROR_CODE_KEY))
            // Never silently replaced.
            assertEquals(1L, h.store.metrics().batchCount)
        }
    }

    @Test
    fun batchIsDeliveredOnlyToTheAddressedPhone(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            h.register(scooter, phoneA)
            h.register(scooter, phoneB)

            val phoneBStream = h.phoneStream()
            phoneBStream.openPhone(phoneB)
            val phoneAStream = h.phoneStream()
            phoneAStream.openPhone(phoneA)

            scooter.upload(telemetry(scooterId, phoneA, batchId, 1, 5, ciphertext))

            val deliveredToA = phoneAStream.await { it.hasBatch() }
            assertEquals(phoneA, deliveredToA.batch.phoneId)

            delay(400)
            assertNull("phone B must not receive phone A's batch", phoneBStream.tryReceive())
        }
    }

    @Test
    fun ttlExpiryProducesAdvisoryGapOnly(): Unit = runBlocking {
        RelayHarness(ttlMs = 150).use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            h.register(scooter, phoneA)
            scooter.upload(telemetry(scooterId, phoneA, batchId, 1, 5, ciphertext))

            delay(300)
            val expired = h.store.expire()
            assertEquals(1, expired.expiredBatches)

            val phone = h.phoneStream()
            phone.openPhone(phoneA)
            val gap = phone.await { it.hasGap() }.gap
            assertEquals("relay_ttl_expired", gap.reason)
            assertEquals(1L, gap.firstMissingSequence)
            assertEquals(5L, gap.lastMissingSequence)
            assertNull(phone.tryReceive())
        }
    }

    @Test
    fun quotaRejectionKeepsExistingCiphertext(): Unit = runBlocking {
        RelayHarness(perScooterQuotaBytes = 100).use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            h.register(scooter, phoneA)

            val eighty = ByteArray(80) { it.toByte() }
            scooter.upload(telemetry(scooterId, phoneA, bytes(1), 1, 5, eighty))
            scooter.send(
                com.olaha.sync.v1.ScooterFrame.newBuilder()
                    .setBatch(telemetry(scooterId, phoneA, bytes(2), 6, 10, eighty))
                    .build(),
            )

            val failure = scooter.expectFailure() as StatusException
            assertEquals(Status.Code.RESOURCE_EXHAUSTED, failure.status.code)
            assertEquals("quota_exceeded", failure.trailers?.get(ERROR_CODE_KEY))
            assertNotNull(failure.trailers?.get(RETRY_AFTER_MS_KEY))
            assertEquals("no eviction of unexpired ciphertext", 1L, h.store.metrics().batchCount)
        }
    }

    @Test
    fun restartKeepsCiphertextRegistrationAndDedupe(): Unit = runBlocking {
        val dir: Path = Files.createTempDirectory("relay-restart-")
        val batch = telemetry(scooterId, phoneA, batchId, 1, 5, ciphertext)
        var accepted = 0L
        RelayHarness(tempDir = dir).use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            h.register(scooter, phoneA)
            accepted = scooter.upload(batch).acceptedAtUnixMs
        }

        RelayHarness(tempDir = dir).use { h ->
            val phone = h.phoneStream()
            phone.openPhone(phoneA)
            val delivery = phone.await { it.hasBatch() }
            assertArrayEquals(ciphertext, delivery.batch.ciphertext.toByteArray())

            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            val retry = scooter.upload(batch)
            assertEquals(accepted, retry.acceptedAtUnixMs)
            assertEquals(1L, h.store.metrics().batchCount)
        }
    }

    @Test
    fun ackAuthenticatorIsForwardedByteIdentically(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            h.register(scooter, phoneA)
            scooter.upload(telemetry(scooterId, phoneA, batchId, 1, 2, ciphertext))

            val phone = h.phoneStream()
            phone.openPhone(phoneA)
            phone.await { it.hasBatch() }

            // Arbitrary bytes: the relay must not parse, re-encode, or validate them.
            val authenticator = ByteString.copyFrom(byteArrayOf(0, 127, -128, -1, 4, 0))
            phone.ack(scooterId, 2, authenticator)

            val forwarded = scooter.await { it.hasPhoneStored() }.phoneStored
            assertEquals(authenticator, forwarded.ackAuthenticator)
            assertEquals(2L, forwarded.throughSequence)
        }
    }

    @Test
    fun ackBeyondDeliveredEvidenceIsRejected(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            h.register(scooter, phoneA)

            val phone = h.phoneStream()
            phone.openPhone(phoneA)
            phone.ack(scooterId, 99, bytes("ack"))

            val failure = phone.expectFailure() as StatusException
            assertEquals(Status.Code.INVALID_ARGUMENT, failure.status.code)
            assertEquals("invalid_ack", failure.trailers?.get(ERROR_CODE_KEY))
            assertEquals(0L, h.store.ackView(scooterId, phoneA))
        }
    }

    @Test
    fun unregisteredPhoneCannotUploadOrFetch(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)

            scooter.send(
                com.olaha.sync.v1.ScooterFrame.newBuilder()
                    .setBatch(telemetry(scooterId, phoneA, batchId, 1, 2, ciphertext))
                    .build(),
            )
            val failure = scooter.expectFailure() as StatusException
            assertEquals(Status.Code.PERMISSION_DENIED, failure.status.code)
            assertEquals("phone_not_registered", failure.trailers?.get(ERROR_CODE_KEY))
        }
    }

    @Test
    fun unsupportedProtocolVersionIsRejected(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.send(
                com.olaha.sync.v1.ScooterFrame.newBuilder().setHello(
                    com.olaha.sync.v1.ScooterHello.newBuilder()
                        .setProtocolVersion(0)
                        .setScooterId(scooterId)
                        .build(),
                ).build(),
            )
            val failure = scooter.expectFailure() as StatusException
            assertEquals(Status.Code.FAILED_PRECONDITION, failure.status.code)
            assertEquals("protocol_version_unsupported", failure.trailers?.get(ERROR_CODE_KEY))
        }
    }

    @Test
    fun operationalFrameBeforeAuthenticationIsRejected(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.send(
                com.olaha.sync.v1.ScooterFrame.newBuilder().setHello(
                    com.olaha.sync.v1.ScooterHello.newBuilder()
                        .setProtocolVersion(1)
                        .setScooterId(scooterId)
                        .build(),
                ).build(),
            )
            scooter.await { it.hasChallenge() }
            scooter.send(
                com.olaha.sync.v1.ScooterFrame.newBuilder().setRegisterPhone(
                    com.olaha.sync.v1.RegisterPhone.newBuilder().setPhoneId(phoneA).build(),
                ).build(),
            )
            val failure = scooter.expectFailure() as StatusException
            assertEquals(Status.Code.FAILED_PRECONDITION, failure.status.code)
            assertEquals("auth_required", failure.trailers?.get(ERROR_CODE_KEY))
        }
    }

    @Test
    fun newerStreamSupersedesOlderStreamForSameDevice(): Unit = runBlocking {
        RelayHarness().use { h ->
            val first = h.scooterStream()
            first.openScooter(scooterId)
            val second = h.scooterStream()
            second.openScooter(scooterId)

            val failure = first.expectFailure() as StatusException
            assertEquals(Status.Code.ABORTED, failure.status.code)
            assertEquals("superseded", failure.trailers?.get(ERROR_CODE_KEY))

            // The newer stream stays usable.
            assertTrue(h.register(second, phoneA).registered)
        }
    }
}

private fun assertArrayEquals(expected: ByteArray, actual: ByteArray) {
    org.junit.Assert.assertArrayEquals(expected, actual)
}

private suspend fun RelayHarness.register(
    scooter: StreamHandle<com.olaha.sync.v1.ScooterFrame, com.olaha.sync.v1.ScooterCommand>,
    phoneId: ByteString,
): com.olaha.sync.v1.PhoneRegistrationResult = scooter.registerPhone(phoneId)
