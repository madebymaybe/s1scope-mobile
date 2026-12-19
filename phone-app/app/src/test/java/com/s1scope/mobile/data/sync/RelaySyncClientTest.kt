package com.s1scope.mobile.data.sync

import com.google.protobuf.ByteString
import com.olaha.protocol.DevEnvelope
import com.olaha.protocol.FieldValue
import com.olaha.protocol.RecordKind
import com.olaha.protocol.RecordPayload
import com.olaha.protocol.RelayAuth
import com.olaha.protocol.SampleField
import com.olaha.protocol.SampleFieldId
import com.olaha.protocol.ScooterId
import com.olaha.protocol.TelemetryRecord
import com.olaha.sync.v1.BatchKind
import com.olaha.sync.v1.DeliveryGap
import com.olaha.sync.v1.EncryptedBatch
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.PhoneHello
import com.olaha.sync.v1.PhoneRelayGrpcKt
import com.olaha.sync.v1.RelayAuthentication
import com.olaha.sync.v1.RelayChallenge
import com.olaha.sync.v1.StoredAck
import io.grpc.ManagedChannel
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Drives [RelaySyncClient.runSession] against a fake in-process gRPC relay, so
 * the real generated stubs, the real transport wiring and the real client state
 * machine are exercised end to end.
 */
class RelaySyncClientTest {

    private val scooter = ScooterId(ByteArray(16) { (it + 0x10).toByte() })
    private val phoneIdHex = "00112233445566778899aabbccddeeff"

    @Test(timeout = 15_000)
    fun `hello carries the persisted phone id and protocol version`() = relayTest(
        FakePhoneRelay(listOf(batchDelivery(1)), closeAfterAcks = 1),
    ) { fake, _, client, channel ->
        GrpcRelayTransport(channel).connect().use { client.runSession(it) }

        assertEquals(1, fake.hellos.size)
        assertEquals(RelaySyncClient.PROTOCOL_VERSION, fake.hellos[0].protocolVersion)
        assertArrayEquals(PhoneId.fromHex(phoneIdHex), fake.hellos[0].phoneId.toByteArray())
        assertEquals("placeholder auth is still sent", 1, fake.authentications.size)
        assertTrue(fake.authentications[0].challengeResponseNonce.size() > 0)
    }

    @Test(timeout = 15_000)
    fun `provisioned relay hello and authentication carry the phone identity proof`() {
        val relayKeys = RelayAuth.generateKeyPair()
        val phoneKeys = RelayAuth.generateKeyPair()
        relayTest(
            fake = FakePhoneRelay(closeAfterDeliveries = true),
            config = RelaySyncConfig(
                host = "in-process",
                port = 1,
                enabled = true,
                phoneIdHex = phoneIdHex,
                relayPublicKeyHex = Hex.encode(relayKeys.publicKey),
            ),
            identity = phoneKeys,
        ) { fake, _, client, channel ->
            GrpcRelayTransport(channel).connect().use { client.runSession(it) }
            assertArrayEquals(phoneKeys.publicKey, fake.hellos.single().identityPublicKey.toByteArray())
            val authentication = fake.authentications.single()
            assertEquals(12, authentication.challengeResponseNonce.size())
            assertEquals(16, authentication.confirmationTag.size())
        }
    }

    @Test(timeout = 15_000)
    fun `local endpoint keeps its legacy handshake even with a relay key configured`() {
        val relayKeys = RelayAuth.generateKeyPair()
        val phoneKeys = RelayAuth.generateKeyPair()
        relayTest(
            fake = FakePhoneRelay(closeAfterDeliveries = true),
            config = RelaySyncConfig(
                host = "in-process",
                port = 1,
                enabled = true,
                phoneIdHex = phoneIdHex,
                relayPublicKeyHex = Hex.encode(relayKeys.publicKey),
            ),
            identity = phoneKeys,
        ) { fake, _, client, channel ->
            val local = SyncEndpoint(
                kind = SyncTransportKind.LOCAL_SCOOTER,
                host = "127.0.0.1",
                port = SyncEndpoint.LOCAL_SYNC_PORT,
                tls = false,
                apiKey = "test-key",
            )
            GrpcRelayTransport(channel).connect().use { client.runSession(it, local) }
            assertTrue(fake.authentications.single().confirmationTag.isEmpty)
        }
    }

    @Test(timeout = 15_000)
    fun `acks follow durable storage and only advance across contiguous sequences`() = relayTest(
        FakePhoneRelay(listOf(batchDelivery(1, 2), batchDelivery(4), batchDelivery(3)), closeAfterAcks = 2),
    ) { fake, store, client, channel ->
        GrpcRelayTransport(channel).connect().use { client.runSession(it) }

        // 4 is held back until 3 arrives, so the acks are 2 then 4.
        assertEquals(listOf(2L, 4L), fake.acks.map { it.throughSequence })
        assertEquals(4L, store.watermark(scooter.bytes))
        assertEquals(4, store.storedCount())
        // The store's event list and the fake relay's ack event are recorded
        // on different coroutines, so ack:2 may land after a later stored
        // event. Assert the ordering guarantees that matter: ack:2 follows the
        // first stored batch, and ack:4 follows all stored batches.
        val relevant = store.events.filter { it.startsWith("stored:") || it.startsWith("ack:") }
        assertEquals(listOf("stored:2", "stored:1", "stored:1"), relevant.filter { it.startsWith("stored:") })
        assertEquals(listOf("ack:2", "ack:4"), relevant.filter { it.startsWith("ack:") })
        assertTrue("ack:2 must follow the first stored batch", relevant.indexOf("ack:2") > relevant.indexOf("stored:2"))
        assertTrue(
            "ack:4 must follow all stored batches",
            relevant.indexOf("ack:4") > relevant.indexOfLast { it.startsWith("stored:") },
        )
    }

    @Test(timeout = 15_000)
    fun `duplicate delivery is deduped and acked once`() {
        val repeated = batchDelivery(1, 2)
        relayTest(FakePhoneRelay(listOf(repeated, repeated), closeAfterAcks = 1)) { fake, store, client, channel ->
            GrpcRelayTransport(channel).connect().use { client.runSession(it) }

            assertEquals(1, fake.acks.size)
            assertEquals(2L, fake.acks[0].throughSequence)
            assertEquals(2, store.storedCount())
            assertEquals(2, store.batchCalls)
            assertEquals(2, client.status.value.duplicates)
        }
    }

    @Test(timeout = 15_000)
    fun `records above a hole are stored but never acknowledged`() = relayTest(
        FakePhoneRelay(listOf(batchDelivery(2)), closeAfterDeliveries = true),
    ) { fake, store, client, channel ->
        GrpcRelayTransport(channel).connect().use { client.runSession(it) }

        assertTrue(fake.acks.isEmpty())
        assertEquals(0L, store.watermark(scooter.bytes))
        assertEquals(1, store.storedCount())
    }

    @Test(timeout = 15_000)
    fun `advisory gap is recorded for display and does not skip sequences`() {
        val gap = PhoneDelivery.newBuilder()
            .setGap(
                DeliveryGap.newBuilder()
                    .setScooterId(ByteString.copyFrom(scooter.bytes))
                    .setFirstMissingSequence(1)
                    .setLastMissingSequence(3)
                    .setReason("relay_ttl_expired")
                    .build()
            )
            .build()

        relayTest(FakePhoneRelay(listOf(gap, batchDelivery(1, 2)), closeAfterAcks = 1)) { fake, store, client, channel ->
            GrpcRelayTransport(channel).connect().use { client.runSession(it) }

            assertEquals(1, store.gapCount())
            assertEquals("relay_ttl_expired", store.gaps()[0].reason)
            assertEquals("the gap did not make 3 ackable", 2L, fake.acks.single().throughSequence)
            assertEquals(2L, store.watermark(scooter.bytes))
        }
    }

    @Test(timeout = 15_000)
    fun `no ack is sent when durable storage fails`() {
        val store = InMemorySyncStore().apply { failNextBatch = true }
        relayTest(FakePhoneRelay(listOf(batchDelivery(1, 2))), store) { fake, _, client, channel ->
            var failure: Throwable? = null
            try {
                GrpcRelayTransport(channel).connect().use { client.runSession(it) }
            } catch (error: Throwable) {
                failure = error
            }

            assertNotNull("storage failure propagates", failure)
            assertEquals("storage failed", failure!!.message)
            assertTrue("nothing was acknowledged", fake.acks.isEmpty())
            assertEquals(0, store.storedCount())
        }
    }

    @Test(timeout = 15_000)
    fun `switching transports resumes from the same watermark without re-storing duplicates`() {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val store = InMemorySyncStore(events)
        val local = SyncEndpoint(
            kind = SyncTransportKind.LOCAL_SCOOTER,
            host = "192.168.29.93",
            port = SyncEndpoint.LOCAL_SYNC_PORT,
            tls = false,
            apiKey = "secret-key",
        )
        val relay = SyncEndpoint(
            kind = SyncTransportKind.RELAY,
            host = "95.135.166.158",
            port = 50051,
            tls = false,
        )

        // First session over the local scooter endpoint: seq 1-2 stored, acked 2.
        relayTest(
            FakePhoneRelay(listOf(batchDelivery(1, 2)), closeAfterAcks = 1, events = events),
            store,
        ) { fake, _, client, channel ->
            GrpcRelayTransport(channel).connect().use { client.runSession(it, local) }

            assertEquals(listOf(2L), fake.acks.map { it.throughSequence })
            assertEquals(
                "Local scooter · 192.168.29.93:50052",
                client.status.value.transportLabel,
            )
        }

        // Second session over the relay: it redelivers seq 2 (already stored)
        // and delivers seq 3. The shared store dedupes seq 2; the relay is
        // acked the stored watermark 2 for the duplicate (so it can drop the
        // redelivery) and then the new contiguous watermark 3. Nothing is
        // re-stored and no ack ever passes the durable watermark.
        relayTest(
            FakePhoneRelay(listOf(batchDelivery(2), batchDelivery(3)), closeAfterAcks = 2, events = events),
            store,
        ) { fake, _, client, channel ->
            GrpcRelayTransport(channel).connect().use { client.runSession(it, relay) }

            assertEquals(3, store.storedCount())
            assertEquals(3L, store.watermark(scooter.bytes))
            assertEquals(listOf(2L, 3L), fake.acks.map { it.throughSequence })
            assertEquals(1, client.status.value.duplicates)
            assertEquals(
                "Relay · 95.135.166.158:50051",
                client.status.value.transportLabel,
            )
        }
    }

    @Test(timeout = 15_000)
    fun `relay ack never exceeds the delivered batch when local sync is ahead`() {
        val store = InMemorySyncStore()
        val local = SyncEndpoint(
            kind = SyncTransportKind.LOCAL_SCOOTER,
            host = "192.168.29.93",
            port = SyncEndpoint.LOCAL_SYNC_PORT,
            tls = false,
            apiKey = "secret-key",
        )
        val relay = SyncEndpoint(
            kind = SyncTransportKind.RELAY,
            host = "95.135.166.158",
            port = 50051,
            tls = false,
        )

        // Local session stores seq 1-3 and acks 3 (shared durable watermark).
        relayTest(
            FakePhoneRelay(listOf(batchDelivery(1, 2, 3)), closeAfterAcks = 1),
            store,
        ) { fake, _, client, channel ->
            GrpcRelayTransport(channel).connect().use { client.runSession(it, local) }
            assertEquals(listOf(3L), fake.acks.map { it.throughSequence })
        }

        // Relay session redelivers the old duplicate batch ending at 2 while
        // the durable watermark is already 3 (ahead of it), then delivers 4.
        // The relay must be acked 2 for the duplicate — never 3, which is
        // past what it has delivered (its ceiling) and would be rejected —
        // and ack 4 once that batch lands.
        relayTest(
            FakePhoneRelay(listOf(batchDelivery(2), batchDelivery(4)), closeAfterAcks = 2),
            store,
        ) { fake, _, client, channel ->
            GrpcRelayTransport(channel).connect().use { client.runSession(it, relay) }

            assertEquals(listOf(2L, 4L), fake.acks.map { it.throughSequence })
            assertEquals(4L, store.watermark(scooter.bytes))
            assertEquals(4, store.storedCount())
            assertEquals(1, client.status.value.duplicates)
        }
    }

    @Test(timeout = 15_000)
    fun `undecodable batch is not acknowledged`() {
        val broken = PhoneDelivery.newBuilder()
            .setBatch(
                batch(1).toBuilder()
                    .setCiphertext(ByteString.copyFrom(byteArrayOf(9, 9, 9)))
                    .build()
            )
            .build()
        relayTest(FakePhoneRelay(listOf(broken), closeAfterDeliveries = true)) { fake, store, client, channel ->
            GrpcRelayTransport(channel).connect().use { client.runSession(it) }

            assertTrue(fake.acks.isEmpty())
            assertEquals(0, store.storedCount())
            assertEquals(1, client.status.value.decodeErrors)
        }
    }

    @Test(timeout = 15_000)
    fun `pre-auth establishment times out when the endpoint never answers`() = runBlocking {
        // The cellular symptom at session level: the hello send hangs queued
        // and no challenge ever arrives. The local pre-auth budget must abort
        // the session (not hang on challenge.await(), and not wait out any
        // longer relay budget) with a transient timeout failure the loop can
        // demote and fall back from.
        val hanging = object : RelayConnection {
            override suspend fun send(frame: PhoneFrame) {
                awaitCancellation()
            }

            override fun deliveries(): Flow<PhoneDelivery> = flow {
                awaitCancellation()
            }

            override fun close() = Unit
        }
        val client = RelaySyncClient(
            store = InMemorySyncStore(),
            config = {
                RelaySyncConfig(host = "in-process", port = 1, enabled = true, phoneIdHex = phoneIdHex)
            },
            localPreAuthTimeoutMs = 250,
        )
        val local = SyncEndpoint(
            kind = SyncTransportKind.LOCAL_SCOOTER,
            host = "192.168.29.93",
            port = SyncEndpoint.LOCAL_SYNC_PORT,
            tls = false,
            apiKey = "secret-key",
        )

        var failure: Throwable? = null
        val startedNanos = System.nanoTime()
        try {
            withTimeout(10_000) { client.runSession(hanging, local) }
        } catch (error: Throwable) {
            failure = error
        }
        val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000

        assertTrue(
            "expected a pre-auth timeout, got $failure",
            failure is SyncPreAuthTimeoutException,
        )
        assertTrue("timed out promptly (took ${elapsedMs}ms)", elapsedMs < 5_000)
        assertEquals("192.168.29.93", client.status.value.endpointHost)
    }

    // --- harness ----------------------------------------------------------

    private fun relayTest(
        fake: FakePhoneRelay,
        store: InMemorySyncStore = InMemorySyncStore(fake.events),
        config: RelaySyncConfig = RelaySyncConfig(
            host = "in-process",
            port = 1,
            enabled = true,
            phoneIdHex = phoneIdHex,
        ),
        identity: RelayAuth.KeyPair? = null,
        block: suspend (FakePhoneRelay, InMemorySyncStore, RelaySyncClient, ManagedChannel) -> Unit,
    ) = runBlocking {
        val client = RelaySyncClient(
            store = store,
            config = { config },
            identity = identity,
        )
        val name = InProcessServerBuilder.generateName()
        val server = InProcessServerBuilder.forName(name).addService(fake).build().start()
        val channel = InProcessChannelBuilder.forName(name).build()
        try {
            block(fake, store, client, channel)
        } finally {
            channel.shutdownNow()
            server.shutdownNow()
        }
    }

    private fun sample(sequence: Long): TelemetryRecord = TelemetryRecord(
        kind = RecordKind.SAMPLE,
        scooterId = scooter,
        sequence = sequence,
        monotonicNanos = sequence * 10,
        wallClockMillis = sequence * 1_000,
        payload = RecordPayload.Sample(
            listOf(
                SampleField(SampleFieldId.SPEED_KMH, FieldValue.F64(sequence.toDouble())),
                SampleField(SampleFieldId.BATTERY_PERCENT, FieldValue.F64(90.0)),
            ),
        ),
    )

    private fun batchDelivery(vararg sequences: Long): PhoneDelivery =
        PhoneDelivery.newBuilder().setBatch(batch(*sequences)).build()

    private fun batch(vararg sequences: Long): EncryptedBatch {
        val records = sequences.map(::sample)
        return EncryptedBatch.newBuilder()
            .setBatchId(ByteString.copyFromUtf8("batch-" + sequences.joinToString("-")))
            .setScooterId(ByteString.copyFrom(scooter.bytes))
            .setPhoneId(ByteString.copyFrom(PhoneId.fromHex(phoneIdHex)!!))
            .setFirstSequence(sequences.min())
            .setLastSequence(sequences.max())
            .setCiphertext(ByteString.copyFrom(DevEnvelope.encode(records)))
            .setEnvelopeVersion(DevEnvelope.VERSION)
            .setKind(BatchKind.BATCH_KIND_TELEMETRY)
            .build()
    }
}

/**
 * Minimal relay: answers Hello with a challenge, sends the scripted deliveries
 * after authentication, and records acks. It can close the stream after a
 * fixed number of acks or right after the deliveries.
 */
private class FakePhoneRelay(
    private val deliveriesAfterAuth: List<PhoneDelivery> = emptyList(),
    private val closeAfterAcks: Int = Int.MAX_VALUE,
    private val closeAfterDeliveries: Boolean = false,
    val events: MutableList<String> = Collections.synchronizedList(mutableListOf()),
) : PhoneRelayGrpcKt.PhoneRelayCoroutineImplBase() {

    val hellos = CopyOnWriteArrayList<PhoneHello>()
    val authentications = CopyOnWriteArrayList<RelayAuthentication>()
    val acks = CopyOnWriteArrayList<StoredAck>()

    override fun connect(requests: Flow<PhoneFrame>): Flow<PhoneDelivery> = channelFlow {
        val out = this
        launch {
            requests.collect { frame ->
                when (frame.frameCase) {
                    PhoneFrame.FrameCase.HELLO -> {
                        hellos += frame.hello
                        out.send(
                            PhoneDelivery.newBuilder()
                                .setChallenge(
                                    RelayChallenge.newBuilder()
                                        .setRelayId(ByteString.copyFromUtf8("fake-relay"))
                                        .setChallenge(ByteString.copyFrom(ByteArray(32)))
                                        .build()
                                )
                                .build()
                        )
                    }

                    PhoneFrame.FrameCase.AUTHENTICATION -> {
                        authentications += frame.authentication
                        for (delivery in deliveriesAfterAuth) out.send(delivery)
                        if (closeAfterDeliveries) out.close()
                    }

                    PhoneFrame.FrameCase.STORED_ACK -> {
                        acks += frame.storedAck
                        events += "ack:${frame.storedAck.throughSequence}"
                        if (acks.size >= closeAfterAcks) out.close()
                    }

                    else -> Unit
                }
            }
        }
    }

}
