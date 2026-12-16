package com.olaha.relay

import com.google.protobuf.ByteString
import com.olaha.relay.grpc.ERROR_CODE_KEY
import com.olaha.relay.grpc.Outgoing
import com.olaha.relay.grpc.PhoneSession
import com.olaha.relay.util.toHex
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.RelayChallenge
import com.olaha.sync.v1.ScooterFrame
import com.olaha.sync.v1.ScooterHello
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * Live telemetry forwarding (CONTRACT_SPEC §3.6): ephemeral, latest-wins,
 * opaque to the relay. These tests run the real gRPC services in-process
 * against a temporary SQLite store (see [RelayHarness]).
 */
class LiveTelemetryIntegrationTest {

    private val scooterId = bytes(0x01, 0x02, 0x03, 0x04)
    private val otherScooterId = bytes(0x7e, 0x7f)
    private val phoneA = bytes(0x11, 0x12)
    private val phoneB = bytes(0x21, 0x22)
    private val phoneC = bytes(0x31, 0x32)
    private val phoneUnregistered = bytes(0x41, 0x42)

    // Deliberately not valid UTF-8 JSON: the relay must forward it opaquely.
    private val payload = byteArrayOf(0, 1, -1, 127, -128) +
        "{\"vehicle\":\"scooter\"}".toByteArray(StandardCharsets.UTF_8)

    @Test
    fun addressedLiveFrameReachesPhoneByteIdenticalAndStoresNothing(): Unit = runBlocking {
        // A 1-byte per-scooter quota proves live frames are never
        // quota-accounted: forwarding succeeds and nothing is stored.
        RelayHarness(perScooterQuotaBytes = 1).use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            scooter.registerPhone(phoneA)
            scooter.registerPhone(phoneB)

            val phoneAStream = h.phoneStream()
            phoneAStream.openPhone(phoneA)
            val phoneBStream = h.phoneStream()
            phoneBStream.openPhone(phoneB)

            val frame = liveTelemetry(
                scooterId = scooterId,
                phoneId = phoneA,
                sentAtUnixMs = 1_700_000_123_456L,
                latestSequence = 99,
                payload = payload,
                payloadVersion = 1,
            )
            scooter.sendLiveTelemetry(frame)

            val delivery = phoneAStream.await { it.hasLiveTelemetry() }
            assertEquals(frame, delivery.liveTelemetry)
            assertEquals(scooterId, delivery.liveTelemetry.scooterId)
            assertEquals(phoneA, delivery.liveTelemetry.phoneId)
            assertEquals(1_700_000_123_456L, delivery.liveTelemetry.sentAtUnixMs)
            assertEquals(99L, delivery.liveTelemetry.latestSequence)
            assertEquals(1, delivery.liveTelemetry.payloadVersion)
            org.junit.Assert.assertArrayEquals(payload, delivery.liveTelemetry.payload.toByteArray())

            delay(400)
            assertNull("addressed frame must not reach phone B", phoneBStream.tryReceive())

            // No DB rows, no ciphertext files, no quota/batch counters.
            val stored = h.store.metrics()
            assertEquals(0L, stored.batchCount)
            assertEquals(0L, stored.ciphertextBytes)
            assertEquals(0L, stored.ackRows)
            assertEquals(0L, stored.pendingGaps)
            assertEquals(0L, h.metrics.batchesStored.get())
            assertEquals(0L, h.metrics.quotaRejections.get())
            assertEquals(0L, h.store.ackView(scooterId, phoneA))
            assertTrue(h.store.pendingBatches(scooterId, phoneA, 0, System.currentTimeMillis()).isEmpty())
            Files.walk(h.tempDir.resolve("ciphertext")).use { stream ->
                assertEquals(0L, stream.filter { Files.isRegularFile(it) }.count())
            }

            assertEquals(1L, h.metrics.liveReceived.get())
            assertEquals(1L, h.metrics.liveForwarded.get())
            assertEquals(0L, h.metrics.liveDroppedNoPhone.get())
            assertEquals(0L, h.metrics.liveDroppedBackpressure.get())
            assertEquals(0L, h.metrics.liveInvalid.get())
        }
    }

    @Test
    fun broadcastLiveFrameReachesAllRegisteredConnectedPhonesOnly(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            scooter.registerPhone(phoneA)
            scooter.registerPhone(phoneB)
            scooter.registerPhone(phoneC) // registered but never connected

            val phoneAStream = h.phoneStream()
            phoneAStream.openPhone(phoneA)
            val phoneBStream = h.phoneStream()
            phoneBStream.openPhone(phoneB)
            // Connected but NOT registered for this scooter: must not receive.
            val unregisteredStream = h.phoneStream()
            unregisteredStream.openPhone(phoneUnregistered)

            val frame = liveTelemetry(scooterId = scooterId, payload = payload)
            assertTrue(frame.phoneId.isEmpty())
            scooter.sendLiveTelemetry(frame)

            assertEquals(frame, phoneAStream.await { it.hasLiveTelemetry() }.liveTelemetry)
            assertEquals(frame, phoneBStream.await { it.hasLiveTelemetry() }.liveTelemetry)

            delay(400)
            assertNull("unregistered connected phone must not receive broadcast", unregisteredStream.tryReceive())

            assertEquals(1L, h.metrics.liveReceived.get())
            // Forwarded counts per-phone deliveries: A and B, not C.
            assertEquals(2L, h.metrics.liveForwarded.get())
            assertEquals(0L, h.metrics.liveDroppedNoPhone.get())
            assertEquals(0L, h.metrics.liveDroppedBackpressure.get())
            assertEquals(0L, h.metrics.liveInvalid.get())
            assertEquals(0L, h.store.metrics().batchCount)
        }
    }

    @Test
    fun wrongScooterLiveFrameIsDroppedAsInvalidAndStreamStaysUsable(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            scooter.registerPhone(phoneA)

            val phone = h.phoneStream()
            phone.openPhone(phoneA)

            scooter.sendLiveTelemetry(
                liveTelemetry(scooterId = otherScooterId, phoneId = phoneA, payload = payload),
            )
            awaitCondition { h.metrics.liveInvalid.get() == 1L }

            delay(400)
            assertNull("frame claiming another scooter must not be forwarded", phone.tryReceive())
            assertEquals(0L, h.metrics.liveForwarded.get())

            // The scooter stream stays usable for a valid frame.
            val validPayload = byteArrayOf(9, 8, 7)
            scooter.sendLiveTelemetry(
                liveTelemetry(scooterId = scooterId, phoneId = phoneA, payload = validPayload),
            )
            val received = phone.await { it.hasLiveTelemetry() }.liveTelemetry
            org.junit.Assert.assertArrayEquals(validPayload, received.payload.toByteArray())

            assertEquals(2L, h.metrics.liveReceived.get())
            assertEquals(1L, h.metrics.liveForwarded.get())
            assertEquals(1L, h.metrics.liveInvalid.get())
        }
    }

    @Test
    fun liveFrameForUnregisteredPhoneIsDroppedAsInvalidAndStreamStaysUsable(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            scooter.registerPhone(phoneA)

            val phoneAStream = h.phoneStream()
            phoneAStream.openPhone(phoneA)
            val phoneBStream = h.phoneStream()
            phoneBStream.openPhone(phoneB) // connected, but not registered for this scooter

            scooter.sendLiveTelemetry(
                liveTelemetry(scooterId = scooterId, phoneId = phoneB, payload = payload),
            )
            awaitCondition { h.metrics.liveInvalid.get() == 1L }

            delay(400)
            assertNull("unregistered addressed phone must not receive", phoneBStream.tryReceive())
            assertNull("frame for phone B must not reach phone A", phoneAStream.tryReceive())
            assertEquals(0L, h.metrics.liveForwarded.get())

            // The scooter stream stays usable.
            scooter.sendLiveTelemetry(liveTelemetry(scooterId = scooterId, phoneId = phoneA, payload = payload))
            assertEquals(payload.toList(), phoneAStream.await { it.hasLiveTelemetry() }.liveTelemetry.payload.toByteArray().toList())
            assertEquals(1L, h.metrics.liveForwarded.get())
            assertEquals(1L, h.metrics.liveInvalid.get())
        }
    }

    @Test
    fun liveFrameBeforeAuthenticationIsRejected(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.send(
                ScooterFrame.newBuilder().setHello(
                    ScooterHello.newBuilder()
                        .setProtocolVersion(1)
                        .setScooterId(scooterId)
                        .build(),
                ).build(),
            )
            scooter.await { it.hasChallenge() }
            scooter.sendLiveTelemetry(liveTelemetry(scooterId = scooterId, phoneId = phoneA, payload = payload))

            val failure = scooter.expectFailure() as StatusException
            assertEquals(Status.Code.FAILED_PRECONDITION, failure.status.code)
            assertEquals("auth_required", failure.trailers?.get(ERROR_CODE_KEY))
            assertEquals(0L, h.metrics.liveReceived.get())
            assertEquals(0L, h.metrics.liveForwarded.get())
        }
    }

    @Test
    fun disconnectedPhoneDropsLiveFrameAndCountsItWithoutReplay(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            scooter.registerPhone(phoneA)

            // Addressed and broadcast forms, with no phone connected.
            scooter.sendLiveTelemetry(liveTelemetry(scooterId = scooterId, phoneId = phoneA, payload = payload))
            scooter.sendLiveTelemetry(liveTelemetry(scooterId = scooterId, payload = payload))
            awaitCondition { h.metrics.liveDroppedNoPhone.get() == 2L }
            assertEquals(0L, h.metrics.liveForwarded.get())

            // Connecting later must not replay the ephemeral frames.
            val phone = h.phoneStream()
            phone.openPhone(phoneA)
            delay(400)
            assertNull("disconnected-phone frames are dropped, not replayed", phone.tryReceive())

            scooter.sendLiveTelemetry(liveTelemetry(scooterId = scooterId, phoneId = phoneA, payload = payload))
            assertEquals(
                scooterId,
                phone.await { it.hasLiveTelemetry() }.liveTelemetry.scooterId,
            )
            assertEquals(3L, h.metrics.liveReceived.get())
            assertEquals(1L, h.metrics.liveForwarded.get())
            assertEquals(2L, h.metrics.liveDroppedNoPhone.get())
            assertEquals(0L, h.store.metrics().batchCount)
        }
    }

    @Test
    fun fullPhoneBufferDropsLiveFrameWithoutBlockingScooterStream(): Unit = runBlocking {
        RelayHarness().use { h ->
            val scooter = h.scooterStream()
            scooter.openScooter(scooterId)
            scooter.registerPhone(phoneA)
            scooter.registerPhone(phoneB)

            val phoneBStream = h.phoneStream()
            phoneBStream.openPhone(phoneB)

            // A real PhoneSession in the registry whose bounded outgoing
            // buffer is already full, so trySend fails without suspending.
            val fullOutgoing = Outgoing<PhoneDelivery>(capacity = 1)
            assertTrue(
                fullOutgoing.send(
                    PhoneDelivery.newBuilder()
                        .setChallenge(RelayChallenge.newBuilder().build())
                        .build(),
                ),
            )
            h.relay.phoneSessions.register(phoneA.toHex(), PhoneSession(phoneA, fullOutgoing))

            scooter.sendLiveTelemetry(liveTelemetry(scooterId = scooterId, phoneId = phoneA, payload = payload))
            awaitCondition { h.metrics.liveDroppedBackpressure.get() == 1L }
            assertEquals(0L, h.metrics.liveForwarded.get())

            // The scooter stream is neither blocked nor terminated: the next
            // frame to a healthy phone is forwarded normally.
            val frameB = liveTelemetry(scooterId = scooterId, phoneId = phoneB, payload = payload)
            scooter.sendLiveTelemetry(frameB)
            assertEquals(frameB, phoneBStream.await { it.hasLiveTelemetry() }.liveTelemetry)

            assertEquals(2L, h.metrics.liveReceived.get())
            assertEquals(1L, h.metrics.liveForwarded.get())
            assertEquals(1L, h.metrics.liveDroppedBackpressure.get())
            assertEquals(0L, h.metrics.liveDroppedNoPhone.get())
        }
    }

    @Test
    fun livePayloadMarkerDoesNotAppearInLogs(): Unit = runBlocking {
        val marker = "LIVE_PAYLOAD_MARKER_DO_NOT_LOG_9f27c1"
        val capture = ByteArrayOutputStream()
        val capturedStream = PrintStream(capture, true, StandardCharsets.UTF_8.name())
        val oldErr = System.err
        val oldOut = System.out
        try {
            System.setErr(capturedStream)
            System.setOut(capturedStream)
            // Probe: proves System.err redirection reaches the SLF4J-simple
            // backend in this environment. If it does not, the assumption
            // below skips the test rather than asserting vacuously.
            LoggerFactory.getLogger("com.olaha.relay.grpc.ScooterRelayService")
                .info("log-capture-probe-marker")

            RelayHarness().use { h ->
                val scooter = h.scooterStream()
                scooter.openScooter(scooterId)
                scooter.registerPhone(phoneA)

                val phone = h.phoneStream()
                phone.openPhone(phoneA)

                val secretPayload = byteArrayOf(0, -1, 127) +
                    "{\"display\":\"$marker\"}".toByteArray(StandardCharsets.UTF_8)
                scooter.sendLiveTelemetry(
                    liveTelemetry(scooterId = scooterId, phoneId = phoneA, payload = secretPayload),
                )
                phone.await { it.hasLiveTelemetry() }
                // Give any asynchronous log write a chance to land in the capture.
                delay(300)
            }
        } finally {
            System.setErr(oldErr)
            System.setOut(oldOut)
        }

        val captured = capture.toString(StandardCharsets.UTF_8)
        assumeTrue(
            "slf4j-simple output stream cannot be captured in this environment",
            captured.contains("log-capture-probe-marker"),
        )
        assertFalse("live payload marker must never appear in logs", captured.contains(marker))
        assertFalse(captured.contains(secretPayloadHexMarker(marker)))
    }

    private fun secretPayloadHexMarker(marker: String): String = marker.toByteArray(StandardCharsets.UTF_8).toHex()

    private suspend fun awaitCondition(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(10)
        }
    }
}
