package com.s1scope.mobile.data.sync

import com.google.protobuf.ByteString
import com.olaha.protocol.LiveTelemetryEnvelope
import com.olaha.protocol.RelayAuth
import com.olaha.protocol.SodiumCrypto
import com.olaha.sync.v1.LiveTelemetryFrame
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.RelayChallenge
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * Drives [RelaySyncClient.runSession] against a scripted fake
 * [RelayConnection] carrying live-telemetry deliveries, so the §3.6 contract
 * is proven at the client: payload v1 is decoded with the state parser and
 * published on `latestLiveState`, while nothing is stored and no
 * acknowledgement is ever sent for a live frame.
 */
class RelayLiveTelemetryTest {

    private val scooterBytes = ByteArray(16) { (it + 0x10).toByte() }
    private val scooterIdHex = Hex.encode(scooterBytes)
    private val phoneIdHex = "00112233445566778899aabbccddeeff"

    /** Fixed phone clock; frames are timed relative to it. */
    private var nowMillis = NOW_MILLIS

    @Test(timeout = 15_000)
    fun `live frame payload v1 is decoded and published with location`() = runBlocking {
        val store = InMemorySyncStore()
        val (client, connection) = runLiveSession(
            store,
            listOf(liveFrame(sentAtMillis = NOW_MILLIS - 1_000)),
        )

        val sample = client.latestLiveState.value
        assertEquals(scooterIdHex, sample?.scooterIdHex)
        assertEquals(NOW_MILLIS - 1_000, sample?.sentAtMillis)
        assertEquals(NOW_MILLIS, sample?.receivedAtMillis)
        assertEquals(SyncTransportKind.RELAY, sample?.transportKind)
        // The v1 payload is the /api/v1/state shape, location included.
        assertEquals(51.5074, sample!!.state.latitude!!, 0.000001)
        assertEquals(-0.1278, sample.state.longitude!!, 0.000001)
        assertEquals(42.0, sample.state.speedKmh!!, 0.0)
        assertEquals(88.0, sample.state.batteryPercent!!, 0.0)
        assertEquals(1L, client.status.value.liveFramesReceived)

        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    @Test(timeout = 15_000)
    fun `live frame over the local scooter endpoint publishes with the local transport`() = runBlocking {
        val store = InMemorySyncStore()
        val local = SyncEndpoint(
            kind = SyncTransportKind.LOCAL_SCOOTER,
            host = "192.168.29.93",
            port = SyncEndpoint.LOCAL_SYNC_PORT,
            tls = false,
            apiKey = "secret-key",
        )
        val (client, connection) = runLiveSession(
            store,
            listOf(liveFrame(sentAtMillis = NOW_MILLIS)),
            endpoint = local,
        )

        assertEquals(SyncTransportKind.LOCAL_SCOOTER, client.latestLiveState.value?.transportKind)
        assertEquals(1L, client.status.value.liveFramesReceived)
        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    @Test(timeout = 15_000)
    fun `unsupported payload version is ignored without crashing or storing`() = runBlocking {
        val store = InMemorySyncStore()
        val (client, connection) = runLiveSession(
            store,
            listOf(
                liveFrame(sentAtMillis = NOW_MILLIS, payloadVersion = 3),
                liveFrame(sentAtMillis = NOW_MILLIS, payloadVersion = 0),
            ),
        )

        assertNull(client.latestLiveState.value)
        assertEquals(2L, client.status.value.liveUnsupportedVersion)
        assertEquals(0L, client.status.value.liveFramesReceived)
        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    @Test(timeout = 15_000)
    fun `unsupported version after a good frame leaves the good sample displayed`() = runBlocking {
        val store = InMemorySyncStore()
        val (client, connection) = runLiveSession(
            store,
            listOf(
                liveFrame(sentAtMillis = NOW_MILLIS - 2_000),
                liveFrame(sentAtMillis = NOW_MILLIS, payloadVersion = 99),
            ),
        )

        assertEquals(NOW_MILLIS - 2_000, client.latestLiveState.value?.sentAtMillis)
        assertEquals(1L, client.status.value.liveFramesReceived)
        assertEquals(1L, client.status.value.liveUnsupportedVersion)
        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    @Test(timeout = 15_000)
    fun `stale sent_at frame is ignored at receipt`() = runBlocking {
        val store = InMemorySyncStore()
        // Sent a minute ago, received now: a sane timestamp already past the
        // 15s freshness window, so it must never be published as live.
        val (client, connection) = runLiveSession(
            store,
            listOf(liveFrame(sentAtMillis = NOW_MILLIS - 60_000)),
        )

        assertNull(client.latestLiveState.value)
        assertEquals(1L, client.status.value.liveStaleIgnored)
        assertEquals(0L, client.status.value.liveFramesReceived)
        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    @Test(timeout = 15_000)
    fun `sent_at slightly ahead of the phone clock is published as fresh`() = runBlocking {
        val store = InMemorySyncStore()
        // Scooter clock 5s ahead of the phone: ordinary skew within the
        // sanity tolerance, so the frame is live on receipt, not stale.
        val (client, connection) = runLiveSession(
            store,
            listOf(liveFrame(sentAtMillis = NOW_MILLIS + 5_000)),
        )

        assertEquals(NOW_MILLIS + 5_000, client.latestLiveState.value?.sentAtMillis)
        assertEquals(1L, client.status.value.liveFramesReceived)
        assertEquals(0L, client.status.value.liveStaleIgnored)
        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    @Test(timeout = 15_000)
    fun `insane far-future sent_at still publishes on the receive time`() = runBlocking {
        val store = InMemorySyncStore()
        // A day ahead: outside the sanity bounds, so sent_at is ignored
        // for freshness and the receive time alone governs — the frame
        // is fresh on arrival, neither stale-ignored nor blocked.
        val (client, connection) = runLiveSession(
            store,
            listOf(liveFrame(sentAtMillis = NOW_MILLIS + 86_400_000)),
        )

        assertEquals(NOW_MILLIS + 86_400_000, client.latestLiveState.value?.sentAtMillis)
        assertEquals(1L, client.status.value.liveFramesReceived)
        assertEquals(0L, client.status.value.liveStaleIgnored)
        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    @Test(timeout = 15_000)
    fun `out of order older live frame does not replace the newer sample`() = runBlocking {
        val store = InMemorySyncStore()
        val (client, connection) = runLiveSession(
            store,
            listOf(
                liveFrame(sentAtMillis = NOW_MILLIS - 1_000),
                liveFrame(sentAtMillis = NOW_MILLIS - 5_000),
            ),
        )

        assertEquals(NOW_MILLIS - 1_000, client.latestLiveState.value?.sentAtMillis)
        assertEquals(1L, client.status.value.liveFramesReceived)
        assertEquals(1L, client.status.value.liveStaleIgnored)
        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    @Test(timeout = 15_000)
    fun `payload scooter id mismatch is ignored and counted`() = runBlocking {
        val store = InMemorySyncStore()
        val otherHex = Hex.encode(ByteArray(16) { 0x77.toByte() })
        val (client, connection) = runLiveSession(
            store,
            listOf(liveFrame(sentAtMillis = NOW_MILLIS, payloadScooterIdHex = otherHex)),
        )

        assertNull(client.latestLiveState.value)
        assertEquals(1L, client.status.value.liveScooterMismatches)
        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    @Test(timeout = 15_000)
    fun `payload scooter id matching the frame is published`() = runBlocking {
        val store = InMemorySyncStore()
        val (client, connection) = runLiveSession(
            store,
            listOf(liveFrame(sentAtMillis = NOW_MILLIS, payloadScooterIdHex = scooterIdHex)),
        )

        assertEquals(scooterIdHex, client.latestLiveState.value?.scooterIdHex)
        assertEquals(0L, client.status.value.liveScooterMismatches)
        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    @Test(timeout = 15_000)
    fun `malformed payload is ignored and counted as a decode error`() = runBlocking {
        val store = InMemorySyncStore()
        val (client, connection) = runLiveSession(
            store,
            listOf(liveFrame(sentAtMillis = NOW_MILLIS, payloadJson = "not json")),
        )

        assertNull(client.latestLiveState.value)
        assertEquals(1L, client.status.value.decodeErrors)
        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    @Test(timeout = 15_000)
    fun `encrypted v2 live frame decrypts and publishes`() = runBlocking {
        val crypto = SodiumCrypto()
        val phoneKeys = RelayAuth.generateKeyPair()
        val scooterKeys = RelayAuth.generateKeyPair()
        val phoneId = PhoneId.fromHex(phoneIdHex)!!
        val sentAt = NOW_MILLIS - 1_000
        val json = stateJson(null)
        val header = LiveTelemetryEnvelope.Header(
            payloadVersion = LiveTelemetryEnvelope.PAYLOAD_VERSION,
            scooterId = scooterBytes,
            phoneId = phoneId,
            sentAtUnixMs = sentAt,
            latestSequence = 42,
        )
        val shared = crypto.x25519(scooterKeys.privateKey, phoneKeys.publicKey)
        val key = LiveTelemetryEnvelope.key(crypto, shared, scooterBytes, phoneId)
        val payload = LiveTelemetryEnvelope.encrypt(
            crypto, header, key, json.toByteArray(Charsets.UTF_8),
        )
        val delivery = PhoneDelivery.newBuilder()
            .setLiveTelemetry(
                LiveTelemetryFrame.newBuilder()
                    .setScooterId(ByteString.copyFrom(scooterBytes))
                    .setPhoneId(ByteString.copyFrom(phoneId))
                    .setSentAtUnixMs(sentAt)
                    .setLatestSequence(42)
                    .setPayload(ByteString.copyFrom(payload))
                    .setPayloadVersion(LiveTelemetryEnvelope.PAYLOAD_VERSION)
                    .build()
            )
            .build()

        val store = InMemorySyncStore()
        val (client, connection) = runLiveSession(
            store,
            listOf(delivery),
            identity = phoneKeys,
            scooterIdentityPublicKeyHex = Hex.encode(scooterKeys.publicKey),
        )

        val sample = client.latestLiveState.value
        assertEquals(scooterIdHex, sample?.scooterIdHex)
        assertEquals(sentAt, sample?.sentAtMillis)
        assertEquals(42.0, sample!!.state.speedKmh!!, 0.0)
        assertEquals(88.0, sample.state.batteryPercent!!, 0.0)
        assertEquals(1L, client.status.value.liveFramesReceived)
        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    @Test(timeout = 15_000)
    fun `encrypted v2 live frame without pinned keys is dropped as a decode error`() = runBlocking {
        val store = InMemorySyncStore()
        val (client, connection) = runLiveSession(
            store,
            listOf(liveFrame(sentAtMillis = NOW_MILLIS, payloadVersion = 2)),
        )

        assertNull(client.latestLiveState.value)
        assertEquals(1L, client.status.value.decodeErrors)
        assertEquals(0L, client.status.value.liveFramesReceived)
        assertNoStoreNoAck(store, client, connection)
        Unit
    }

    // --- harness ------------------------------------------------------------

    private val relayEndpoint = SyncEndpoint(
        kind = SyncTransportKind.RELAY,
        host = "relay.invalid",
        port = 50051,
        tls = false,
    )

    private suspend fun runLiveSession(
        store: InMemorySyncStore,
        deliveries: List<PhoneDelivery>,
        endpoint: SyncEndpoint? = relayEndpoint,
        identity: RelayAuth.KeyPair? = null,
        scooterIdentityPublicKeyHex: String = "",
    ): Pair<RelaySyncClient, FakeLiveConnection> {
        val connection = FakeLiveConnection(deliveries)
        val client = RelaySyncClient(
            store = store,
            config = {
                RelaySyncConfig(
                    host = "in-process",
                    port = 1,
                    enabled = true,
                    phoneIdHex = phoneIdHex,
                    scooterIdentityPublicKeyHex = scooterIdentityPublicKeyHex,
                )
            },
            clock = { nowMillis },
            identity = identity,
        )
        client.runSession(connection, endpoint)
        return client to connection
    }

    /** Ephemerality is the contract: no store call, no watermark, no ack. */
    private fun assertNoStoreNoAck(
        store: InMemorySyncStore,
        client: RelaySyncClient,
        connection: FakeLiveConnection,
    ) {
        assertEquals("live frames never reach the sync store", 0, store.batchCalls)
        assertEquals(0, store.storedCount())
        assertEquals(0L, store.watermark(scooterBytes))
        assertTrue(
            "live frames are never acknowledged",
            connection.sentFrames.none { it.frameCase == PhoneFrame.FrameCase.STORED_ACK },
        )
        assertEquals(0L, client.status.value.acksSent)
    }

    private fun liveFrame(
        sentAtMillis: Long,
        payloadVersion: Int = 1,
        payloadScooterIdHex: String? = null,
        payloadJson: String? = null,
    ): PhoneDelivery {
        val json = payloadJson ?: stateJson(payloadScooterIdHex)
        return PhoneDelivery.newBuilder()
            .setLiveTelemetry(
                LiveTelemetryFrame.newBuilder()
                    .setScooterId(ByteString.copyFrom(scooterBytes))
                    .setPhoneId(ByteString.copyFrom(PhoneId.fromHex(phoneIdHex)!!))
                    .setSentAtUnixMs(sentAtMillis)
                    // Informational only in the contract; the client must not
                    // turn it into a watermark, a store write, or an ack.
                    .setLatestSequence(42)
                    .setPayload(ByteString.copyFromUtf8(json))
                    .setPayloadVersion(payloadVersion)
                    .build()
            )
            .build()
    }

    private fun stateJson(payloadScooterIdHex: String?): String {
        val scooterField = payloadScooterIdHex?.let { """"scooter_id": "$it",""" } ?: ""
        return """{$scooterField
          "connected": true,
          "telemetry_status": "active",
          "speed_kmh": 42,
          "battery_percent": 88,
          "odometer_km": 1234.5,
          "latitude": 51.5074,
          "longitude": -0.1278,
          "location_accuracy_m": 4.5,
          "location_provider": "gps",
          "frames_per_second": 17
        }"""
    }

    /**
     * Scripted connection: answers the hello with a challenge, then delivers
     * the scripted frames and ends the stream. Records every sent frame so
     * tests can prove no `StoredAck` was ever sent.
     */
    private class FakeLiveConnection(
        private val deliveriesAfterChallenge: List<PhoneDelivery>,
    ) : RelayConnection {
        val sentFrames: MutableList<PhoneFrame> = Collections.synchronizedList(mutableListOf())

        override suspend fun send(frame: PhoneFrame) {
            sentFrames += frame
        }

        override fun deliveries(): Flow<PhoneDelivery> = flow {
            emit(
                PhoneDelivery.newBuilder()
                    .setChallenge(
                        RelayChallenge.newBuilder()
                            .setRelayId(ByteString.copyFromUtf8("fake-relay"))
                            .setChallenge(ByteString.copyFrom(ByteArray(32)))
                            .build()
                    )
                    .build()
            )
            deliveriesAfterChallenge.forEach { emit(it) }
        }

        override fun close() = Unit
    }

    private companion object {
        const val NOW_MILLIS = 1_700_000_000_000L
    }
}
