package com.olaha.relay.grpc

import com.google.protobuf.ByteString
import com.olaha.relay.config.RelayConfig
import com.olaha.relay.metrics.RelayMetrics
import com.olaha.relay.storage.AckResult
import com.olaha.relay.storage.SqliteRelayStore
import com.olaha.relay.util.randomBytes
import com.olaha.relay.util.toHex
import com.olaha.sync.v1.DeliveryGap
import com.olaha.sync.v1.EncryptedBatch
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.PhoneHello
import com.olaha.sync.v1.PhoneRelayGrpcKt
import com.olaha.sync.v1.PhoneStored
import com.olaha.sync.v1.RelayChallenge
import com.olaha.sync.v1.ScooterCommand
import io.grpc.Status
import io.grpc.StatusException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * `PhoneRelay.Connect`: per-phone delivery of queued opaque batches, advisory
 * gaps, and opaque forwarding of the phone's ack to the owning scooter.
 *
 * The relay validates an ack only against its own delivery ledger (CONTRACT_SPEC
 * C4). It never authenticates the ack and never treats it as deletion
 * authority.
 */
class PhoneRelayService(
    private val store: SqliteRelayStore,
    private val scooterSessions: SessionRegistry<ScooterSession>,
    private val phoneSessions: SessionRegistry<PhoneSession>,
    private val config: RelayConfig,
    private val metrics: RelayMetrics,
    private val clock: () -> Long = System::currentTimeMillis,
) : PhoneRelayGrpcKt.PhoneRelayCoroutineImplBase() {

    private val log = LoggerFactory.getLogger(PhoneRelayService::class.java)

    override fun connect(requests: Flow<PhoneFrame>): Flow<PhoneDelivery> = channelFlow {
        val outgoing = Outgoing<PhoneDelivery>()
        val authenticated = AtomicBoolean(false)
        var hello: PhoneHello? = null
        var authenticationSeen = false
        var session: PhoneSession? = null
        var authDeadline: Job? = null

        val reader = launch {
            try {
                requests.collect { frame ->
                    when (frame.frameCase) {
                        PhoneFrame.FrameCase.HELLO -> {
                            if (hello != null) fail(Status.Code.INVALID_ARGUMENT, RelayErrorCodes.DUPLICATE_HELLO, "second Hello on the stream")
                            val h = frame.hello
                            if (h.phoneId.isEmpty()) fail(Status.Code.INVALID_ARGUMENT, RelayErrorCodes.BATCH_MALFORMED, "hello phone_id is empty")
                            if (ProtocolVersions.negotiate(h.protocolVersion) == null) throw protocolVersionUnsupported(h.protocolVersion)
                            hello = h
                            outgoing.send(
                                PhoneDelivery.newBuilder().setChallenge(
                                    RelayChallenge.newBuilder()
                                        .setRelayId(ByteString.copyFrom(config.relayId))
                                        .setChallenge(ByteString.copyFrom(randomBytes(32)))
                                        .build(),
                                ).build(),
                            )
                        }

                        PhoneFrame.FrameCase.AUTHENTICATION -> {
                            if (hello == null) throw invalidFrameOrder("authentication before Hello")
                            if (authenticationSeen) throw authFailed("second authentication frame")
                            authenticationSeen = true
                            // TODO(security): verify the challenge response against the
                            // phone identity key. Framing only for now (CONTRACT_SPEC §3.5).
                            if (config.requireAuthentication && frame.authentication.challengeResponseNonce.isEmpty()) {
                                throw authFailed("empty challenge response")
                            }
                            authenticated.set(true)
                            authDeadline?.cancel()
                            val h = hello!!
                            val s = PhoneSession(h.phoneId, outgoing)
                            session = s
                            phoneSessions.register(h.phoneId.toHex(), s)
                            launchDeliveryLoop(s)
                            log.debug("phone {} authenticated (placeholder)", h.phoneId.toHex().take(8))
                        }

                        PhoneFrame.FrameCase.STORED_ACK -> {
                            if (!authenticated.get()) throw authRequired()
                            handleStoredAck(frame, hello!!)
                        }

                        PhoneFrame.FrameCase.FRAME_NOT_SET -> Unit
                        else -> Unit
                    }
                }
            } catch (e: StatusException) {
                metrics.streamErrors.incrementAndGet()
                outgoing.terminate(e)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                metrics.streamErrors.incrementAndGet()
                log.warn("phone stream failed: {}", e.message)
                outgoing.terminate(internalError())
            } finally {
                session?.let { phoneSessions.remove(it.phoneId.toHex(), it) }
                outgoing.close()
            }
        }

        authDeadline = launch {
            delay(config.authDeadline.toMillis())
            if (!authenticated.get()) outgoing.terminate(authTimeout())
        }

        outgoing.consume { send(it) }
        reader.join()
    }

    private fun kotlinx.coroutines.CoroutineScope.launchDeliveryLoop(session: PhoneSession) {
        launch {
            // Initial flush plus one flush per wake-up. CONFLATED keeps a burst
            // of uploads from queueing redundant scans.
            session.trigger.trySend(Unit)
            for (unused in session.trigger) {
                try {
                    deliverPending(session)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    log.warn("phone {} delivery scan failed: {}", session.phoneId.toHex().take(8), e.message)
                }
            }
        }
    }

    private suspend fun deliverPending(session: PhoneSession) {
        val now = clock()
        withContext(Dispatchers.IO) {
            for (scooterId in store.registeredScooters(session.phoneId)) {
                val scooterKey = scooterId.toHex()
                val ack = store.ackView(scooterId, session.phoneId)
                val since = max(ack, session.sentThrough[scooterKey] ?: 0L)

                val heldRanges = ArrayList<LongRange>()
                for (batch in store.pendingBatches(scooterId, session.phoneId, since, now)) {
                    val ciphertext = try {
                        store.readCiphertext(batch)
                    } catch (e: Exception) {
                        log.warn(
                            "cannot read ciphertext for batch {}: {}",
                            batch.key.batchId.toHex().take(16), e.message,
                        )
                        continue
                    }
                    val delivery = PhoneDelivery.newBuilder().setBatch(
                        EncryptedBatch.newBuilder()
                            .setBatchId(batch.key.batchId)
                            .setScooterId(batch.key.scooterId)
                            .setPhoneId(batch.key.phoneId)
                            .setFirstSequence(batch.firstSequence)
                            .setLastSequence(batch.lastSequence)
                            .setCiphertext(ByteString.copyFrom(ciphertext))
                            .setEnvelopeVersion(batch.envelopeVersion)
                            .setKindValue(batch.kind)
                            .build(),
                    ).build()
                    // Enqueue and record the delivery ledger entry atomically
                    // with respect to ack validation (see withDeliveryOrdering).
                    val queued = store.withDeliveryOrdering {
                        if (session.outgoing.send(delivery)) {
                            store.recordDelivered(batch, now)
                            true
                        } else {
                            false
                        }
                    }
                    if (queued) {
                        session.sentThrough[scooterKey] = batch.lastSequence
                        heldRanges += batch.firstSequence..batch.lastSequence
                        metrics.batchesDelivered.incrementAndGet()
                    }
                }

                for (gap in store.pendingGaps(scooterId, session.phoneId)) {
                    // G2: a gap is advisory, above the ack view, and never
                    // overlaps ciphertext the relay still holds.
                    if (gap.lastSequence <= ack) {
                        store.markGapDelivered(gap)
                        continue
                    }
                    if (heldRanges.any { it.first <= gap.lastSequence && gap.firstSequence <= it.last }) continue
                    val delivery = PhoneDelivery.newBuilder().setGap(
                        DeliveryGap.newBuilder()
                            .setScooterId(gap.scooterId)
                            .setFirstMissingSequence(gap.firstSequence)
                            .setLastMissingSequence(gap.lastSequence)
                            .setReason(gap.reason)
                            .build(),
                    ).build()
                    if (session.outgoing.send(delivery)) {
                        store.markGapDelivered(gap)
                        metrics.gapsDelivered.incrementAndGet()
                    }
                }
            }
        }
    }

    private suspend fun handleStoredAck(frame: PhoneFrame, hello: PhoneHello) {
        val ack = frame.storedAck
        if (ack.scooterId.isEmpty()) throw invalidAck("StoredAck scooter_id is empty")
        val result = withContext(Dispatchers.IO) {
            store.recordAck(ack.scooterId, hello.phoneId, ack.throughSequence, clock())
        }
        when (result) {
            is AckResult.Accepted -> {
                metrics.acksAccepted.incrementAndGet()
                forwardAckToScooter(ack.scooterId, hello.phoneId, ack.throughSequence, ack.ackAuthenticator)
            }

            is AckResult.Stale -> metrics.acksStale.incrementAndGet()

            is AckResult.Invalid -> {
                metrics.acksRejected.incrementAndGet()
                throw invalidAck(result.reason)
            }

            AckResult.NotRegistered -> {
                metrics.acksRejected.incrementAndGet()
                throw phoneNotRegistered("phone is not registered for this scooter")
            }
        }
    }

    private fun forwardAckToScooter(
        scooterId: ByteString,
        phoneId: ByteString,
        throughSequence: Long,
        ackAuthenticator: ByteString,
    ) {
        val scooter = scooterSessions.get(scooterId.toHex())
        if (scooter == null) {
            metrics.acksNotForwarded.incrementAndGet()
            log.debug("no scooter stream for {}; ack not forwarded", scooterId.toHex().take(8))
            return
        }
        // The authenticator is forwarded byte-identically. The relay neither
        // validates nor synthesizes it (ADR-0004 T1, CONTRACT_SPEC C11).
        val forwarded = scooter.outgoing.send(
            ScooterCommand.newBuilder().setPhoneStored(
                PhoneStored.newBuilder()
                    .setPhoneId(phoneId)
                    .setThroughSequence(throughSequence)
                    .setAckAuthenticator(ackAuthenticator)
                    .build(),
            ).build(),
        )
        if (forwarded) metrics.acksForwarded.incrementAndGet() else metrics.acksNotForwarded.incrementAndGet()
    }
}
