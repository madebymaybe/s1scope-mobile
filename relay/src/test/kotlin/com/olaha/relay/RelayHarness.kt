package com.olaha.relay

import com.google.protobuf.ByteString
import com.olaha.relay.config.RelayConfig
import com.olaha.relay.metrics.RelayMetrics
import com.olaha.relay.storage.SqliteRelayStore
import com.olaha.sync.v1.BatchKind
import com.olaha.sync.v1.EncryptedBatch
import com.olaha.sync.v1.LiveTelemetryFrame
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.PhoneHello
import com.olaha.sync.v1.PhoneRelayGrpcKt
import com.olaha.sync.v1.PhoneStored
import com.olaha.sync.v1.PhoneRegistrationResult
import com.olaha.sync.v1.RegisterPhone
import com.olaha.sync.v1.RelayAuthentication
import com.olaha.sync.v1.RelayChallenge
import com.olaha.sync.v1.RelayStored
import com.olaha.sync.v1.ScooterCommand
import com.olaha.sync.v1.ScooterFrame
import com.olaha.sync.v1.ScooterHello
import com.olaha.sync.v1.ScooterRelayGrpcKt
import com.olaha.sync.v1.StoredAck
import io.grpc.ManagedChannel
import io.grpc.Server
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/** In-process gRPC server backed by a real SQLite store in a temp directory. */
class RelayHarness(
    val tempDir: Path = Files.createTempDirectory("relay-test-"),
    ttlMs: Long = 60_000,
    perScooterQuotaBytes: Long = 128L * 1024 * 1024,
    globalCapBytes: Long = 1024L * 1024 * 1024,
    maxBatchBytes: Int = 1024 * 1024,
    authDeadlineMs: Long = 5_000,
) : Closeable {
    val config = RelayConfig(
        listenPort = 0,
        dataDir = tempDir,
        ttl = Duration.ofMillis(ttlMs),
        perScooterQuotaBytes = perScooterQuotaBytes,
        globalCapBytes = globalCapBytes,
        maxBatchBytes = maxBatchBytes,
        authDeadline = Duration.ofMillis(authDeadlineMs),
        reaperInterval = Duration.ofHours(1),
        metricsLogInterval = Duration.ofHours(1),
    )
    val store = SqliteRelayStore(tempDir)
    val metrics = RelayMetrics()
    val relay = RelayServer(config, store, metrics)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val serverName = "relay-test-" + UUID.randomUUID()
    private val server: Server = InProcessServerBuilder.forName(serverName)
        .addService(relay.scooterService)
        .addService(relay.phoneService)
        .build()
        .start()
    private val channel: ManagedChannel = InProcessChannelBuilder.forName(serverName).build()

    fun scooterStream(): StreamHandle<ScooterFrame, ScooterCommand> {
        val stub = ScooterRelayGrpcKt.ScooterRelayCoroutineStub(channel)
        return stream { requests -> stub.connect(requests) }
    }

    fun phoneStream(): StreamHandle<PhoneFrame, PhoneDelivery> {
        val stub = PhoneRelayGrpcKt.PhoneRelayCoroutineStub(channel)
        return stream { requests -> stub.connect(requests) }
    }

    private fun <Req, Resp> stream(call: (Flow<Req>) -> Flow<Resp>): StreamHandle<Req, Resp> {
        val requests = Channel<Req>(Channel.UNLIMITED)
        val responses = Channel<Resp>(Channel.UNLIMITED)
        val failure = CompletableDeferred<Throwable?>()
        val job = scope.launch {
            try {
                call(requests.consumeAsFlow()).collect { responses.send(it) }
                failure.complete(null)
            } catch (t: Throwable) {
                failure.complete(t)
            } finally {
                responses.close()
            }
        }
        return StreamHandle(requests, responses, job, failure)
    }

    override fun close() {
        scope.cancel()
        channel.shutdownNow()
        server.shutdownNow()
        store.close()
    }
}

/**
 * One bidirectional stream. Server frames are buffered so tests can await a
 * specific frame type without losing earlier ones.
 */
class StreamHandle<Req, Resp>(
    private val requests: SendChannel<Req>,
    private val responses: ReceiveChannel<Resp>,
    private val job: Job,
    private val failure: CompletableDeferred<Throwable?>,
) : Closeable {
    suspend fun send(frame: Req) {
        requests.send(frame)
    }

    suspend fun await(timeoutMs: Long = DEFAULT_TIMEOUT_MS, predicate: (Resp) -> Boolean = { true }): Resp =
        withTimeout(timeoutMs) {
            while (true) {
                val next = responses.receiveCatching()
                if (next.isClosed) {
                    val cause = failure.await()
                    throw cause ?: IllegalStateException("stream closed without a matching frame")
                }
                val value = next.getOrThrow()
                if (predicate(value)) return@withTimeout value
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

    suspend fun expectFailure(timeoutMs: Long = DEFAULT_TIMEOUT_MS): Throwable = withTimeout(timeoutMs) {
        while (true) {
            val next = responses.receiveCatching()
            if (next.isClosed) return@withTimeout failure.await() ?: error("stream closed normally")
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    fun tryReceive(): Resp? {
        val next = responses.tryReceive()
        return if (next.isSuccess) next.getOrThrow() else null
    }

    override fun close() {
        requests.close()
        job.cancel()
    }
}

// ------------------------------------------------------------ test helpers

fun bytes(vararg values: Int): ByteString =
    ByteString.copyFrom(values.map { it.toByte() }.toByteArray())

fun bytes(text: String): ByteString = ByteString.copyFromUtf8(text)

fun telemetry(
    scooterId: ByteString,
    phoneId: ByteString,
    batchId: ByteString,
    first: Long,
    last: Long,
    ciphertext: ByteArray,
    kind: BatchKind = BatchKind.BATCH_KIND_TELEMETRY,
    envelopeVersion: Int = 1,
): EncryptedBatch = EncryptedBatch.newBuilder()
    .setBatchId(batchId)
    .setScooterId(scooterId)
    .setPhoneId(phoneId)
    .setFirstSequence(first)
    .setLastSequence(last)
    .setCiphertext(ByteString.copyFrom(ciphertext))
    .setEnvelopeVersion(envelopeVersion)
    .setKind(kind)
    .build()

suspend fun StreamHandle<ScooterFrame, ScooterCommand>.openScooter(scooterId: ByteString): RelayChallenge {
    send(
        ScooterFrame.newBuilder().setHello(
            ScooterHello.newBuilder()
                .setProtocolVersion(1)
                .setScooterId(scooterId)
                .setIdentityPublicKey(bytes("scooter-identity-key"))
                .build(),
        ).build(),
    )
    val challenge = await { it.hasChallenge() }.challenge
    send(
        ScooterFrame.newBuilder().setAuthentication(
            RelayAuthentication.newBuilder()
                .setChallengeResponseNonce(bytes("placeholder-response"))
                .setConfirmationTag(bytes("placeholder-tag"))
                .build(),
        ).build(),
    )
    return challenge
}

suspend fun StreamHandle<PhoneFrame, PhoneDelivery>.openPhone(phoneId: ByteString): RelayChallenge {
    send(
        PhoneFrame.newBuilder().setHello(
            PhoneHello.newBuilder()
                .setProtocolVersion(1)
                .setPhoneId(phoneId)
                .setIdentityPublicKey(bytes("phone-identity-key"))
                .build(),
        ).build(),
    )
    val challenge = await { it.hasChallenge() }.challenge
    send(
        PhoneFrame.newBuilder().setAuthentication(
            RelayAuthentication.newBuilder()
                .setChallengeResponseNonce(bytes("placeholder-response"))
                .setConfirmationTag(bytes("placeholder-tag"))
                .build(),
        ).build(),
    )
    return challenge
}

suspend fun StreamHandle<ScooterFrame, ScooterCommand>.registerPhone(
    phoneId: ByteString,
    identityKey: ByteString = bytes("phone-identity-key"),
): PhoneRegistrationResult {
    send(
        ScooterFrame.newBuilder().setRegisterPhone(
            RegisterPhone.newBuilder()
                .setPhoneId(phoneId)
                .setPhoneIdentityPublicKey(identityKey)
                .build(),
        ).build(),
    )
    return await { it.hasPhoneRegistration() && it.phoneRegistration.phoneId == phoneId }.phoneRegistration
}

suspend fun StreamHandle<ScooterFrame, ScooterCommand>.revokePhone(phoneId: ByteString): PhoneRegistrationResult {
    send(
        ScooterFrame.newBuilder().setRevokePhone(
            com.olaha.sync.v1.RevokePhone.newBuilder().setPhoneId(phoneId).build(),
        ).build(),
    )
    return await { it.hasPhoneRegistration() && it.phoneRegistration.phoneId == phoneId }.phoneRegistration
}

suspend fun StreamHandle<ScooterFrame, ScooterCommand>.upload(batch: EncryptedBatch): RelayStored {
    send(ScooterFrame.newBuilder().setBatch(batch).build())
    return await { it.hasRelayStored() && it.relayStored.batchId == batch.batchId }.relayStored
}

fun liveTelemetry(
    scooterId: ByteString,
    phoneId: ByteString = ByteString.EMPTY,
    sentAtUnixMs: Long = 1_700_000_000_000L,
    latestSequence: Long = 42,
    payload: ByteArray = byteArrayOf(1, 2, 3),
    payloadVersion: Int = 1,
): LiveTelemetryFrame = LiveTelemetryFrame.newBuilder()
    .setScooterId(scooterId)
    .setPhoneId(phoneId)
    .setSentAtUnixMs(sentAtUnixMs)
    .setLatestSequence(latestSequence)
    .setPayload(ByteString.copyFrom(payload))
    .setPayloadVersion(payloadVersion)
    .build()

suspend fun StreamHandle<ScooterFrame, ScooterCommand>.sendLiveTelemetry(frame: LiveTelemetryFrame) {
    send(ScooterFrame.newBuilder().setLiveTelemetry(frame).build())
}

suspend fun StreamHandle<PhoneFrame, PhoneDelivery>.ack(
    scooterId: ByteString,
    throughSequence: Long,
    authenticator: ByteString,
) {
    send(
        PhoneFrame.newBuilder().setStoredAck(
            StoredAck.newBuilder()
                .setScooterId(scooterId)
                .setThroughSequence(throughSequence)
                .setAckAuthenticator(authenticator)
                .build(),
        ).build(),
    )
}

fun phoneStored(sequence: Long): PhoneStored = PhoneStored.newBuilder().setThroughSequence(sequence).build()

/**
 * Generous enough for a loaded CI runner while still failing fast on a real
 * deadlock. The integration tests synchronize on actual stream frames; this is
 * only a safety net.
 */
const val DEFAULT_TIMEOUT_MS = 30_000L
