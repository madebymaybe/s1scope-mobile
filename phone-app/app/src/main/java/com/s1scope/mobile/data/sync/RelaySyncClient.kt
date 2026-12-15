package com.s1scope.mobile.data.sync

import com.google.protobuf.ByteString
import com.olaha.sync.v1.DeliveryGap
import com.olaha.sync.v1.EncryptedBatch
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.PhoneHello
import com.olaha.sync.v1.RelayAuthentication
import com.olaha.sync.v1.StoredAck
import com.s1scope.mobile.log.AppLog
import com.s1scope.mobile.log.LogMasking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlin.math.max

/**
 * Phone half of the sync pipeline: node -> relay -> phone.
 *
 * Responsibilities:
 * - Dial the configured relay and keep the phone-initiated `PhoneRelay.Connect`
 *   stream open: `PhoneHello`, the authentication placeholder, then deliveries.
 * - Decode each `EncryptedBatch` with the protocol's dev envelope, dedupe by
 *   (scooter_id, sequence) through the durable ledger, and acknowledge the
 *   contiguous stored watermark only after the store has committed.
 * - Record advisory `DeliveryGap`s for display. A gap never advances the
 *   watermark and is never treated as terminal loss.
 * - Reconnect with jittered exponential backoff. A default-network change
 *   (Wi-Fi <-> mobile data) closes the current stream first, resets the
 *   backoff and reconnects immediately, so the relay never has to supersede a
 *   stale stream from this phone. Batches are processed one at a time and
 *   nothing payload-shaped is retained or logged.
 *
 * The relay is untrusted for the authenticity of the data it routes
 * (ADR-0004): this client only relies on it for transport, and acks are
 * advisory until the end-to-end authenticator exists.
 */
class RelaySyncClient(
    private val store: SyncStore,
    private val config: () -> RelaySyncConfig,
    private val transportFactory: (RelaySyncConfig) -> RelayTransport = {
        GrpcRelayTransport(it.host, it.port, it.tls)
    },
    private val backoff: Backoff = Backoff(),
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val networkMonitor: NetworkMonitor = NetworkMonitor.None,
) {
    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    @Volatile
    private var job: Job? = null

    fun isRunning(): Boolean = job?.isActive == true

    /**
     * Launches the reconnect loop in its own supervisor subtree of [scope], so
     * a sync failure cannot cancel the LAN telemetry work.
     *
     * @return true when a coroutine was launched.
     */
    fun start(scope: CoroutineScope): Boolean {
        if (job?.isActive == true) {
            AppLog.d(TAG, "start ignored: already running")
            return false
        }
        val cfg = config()
        if (!cfg.isConfigured()) {
            AppLog.i(TAG, "start skipped: relay is not configured")
            update { it.copy(running = false, connected = false, phase = SyncPhase.DISABLED) }
            return false
        }
        val supervisor = SupervisorJob(scope.coroutineContext[Job])
        val childScope = CoroutineScope(
            scope.coroutineContext + supervisor + CoroutineName("relay-sync")
        )
        AppLog.i(
            TAG,
            "start host=${cfg.host} port=${cfg.port} tls=${cfg.tls} " +
                "phone=${cfg.phoneIdHex.take(8)}…",
        )
        job = childScope.launch(dispatcher) { runLoop() }
        return true
    }

    fun stop() {
        if (job != null) AppLog.i(TAG, "stop requested")
        job?.cancel()
        job = null
    }

    // --- reconnect loop ---------------------------------------------------

    private suspend fun CoroutineScope.runLoop() {
        val existingGaps = runCatching { store.gapCount() }.getOrDefault(0)
        AppLog.i(TAG, "loop started existingGaps=$existingGaps")
        update {
            it.copy(
                running = true,
                connected = false,
                phase = SyncPhase.CONNECTING,
                lastError = null,
                reconnectReason = null,
                nextRetryInMs = null,
                retryAtMillis = null,
                gapCount = existingGaps,
            )
        }
        // Conflated: a burst of callbacks (for example onLost + onAvailable for
        // one switch) collapses into a single "something changed".
        val networkChanges = Channel<Unit>(Channel.CONFLATED)
        val monitorJob = launch {
            try {
                networkMonitor.changes().collect { networkChanges.trySend(Unit) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.w(TAG, "network monitor stopped: ${error.javaClass.simpleName}")
            }
        }
        var attempt = 0
        try {
            while (currentCoroutineContext().isActive) {
                val cfg = config()
                if (!cfg.isConfigured()) {
                    AppLog.i(TAG, "loop stopping: relay is no longer configured")
                    update { it.copy(phase = SyncPhase.DISABLED, connected = false) }
                    return
                }
                var escalateBackoff = false
                when (val outcome = runAttempt(cfg, networkChanges)) {
                    AttemptOutcome.NetworkChanged -> {
                        attempt = 0
                        AppLog.i(TAG, "reconnecting immediately after network change")
                        update {
                            it.copy(
                                connected = false,
                                phase = SyncPhase.CONNECTING,
                                lastError = null,
                                reconnectReason = ReconnectReason.NETWORK_CHANGE,
                                consecutiveFailures = 0,
                                nextRetryInMs = null,
                                retryAtMillis = null,
                            )
                        }
                        continue
                    }

                    is AttemptOutcome.Ended -> {
                        val error = outcome.error
                        if (error == null) {
                            // A stream that ended cleanly still reconnects, but
                            // does not escalate the backoff.
                            AppLog.i(TAG, "session ended cleanly; reconnecting")
                            attempt = 0
                            update {
                                it.copy(
                                    connected = false,
                                    reconnectReason = ReconnectReason.STREAM_ENDED,
                                )
                            }
                        } else {
                            val classification = SyncErrors.classify(error)
                            AppLog.w(
                                TAG,
                                "session failed: ${classification.detail} " +
                                    "consecutive=${_status.value.consecutiveFailures + 1}",
                            )
                            if (classification.kind == SyncErrors.Kind.TERMINAL) {
                                AppLog.w(TAG, "terminal relay error; stopping the loop")
                                update {
                                    it.copy(
                                        connected = false,
                                        phase = SyncPhase.ERROR,
                                        lastError = classification.userMessage,
                                        reconnectReason = null,
                                        consecutiveFailures = it.consecutiveFailures + 1,
                                        nextRetryInMs = null,
                                        retryAtMillis = null,
                                    )
                                }
                                return
                            }
                            update {
                                it.copy(
                                    connected = false,
                                    lastError = null,
                                    reconnectReason = reconnectReasonFor(classification),
                                    consecutiveFailures = it.consecutiveFailures + 1,
                                )
                            }
                            escalateBackoff = true
                        }
                    }
                }
                val delayMs = retryDelayMillis(attempt)
                // Only a failure escalates; a clean end restarts from the floor.
                attempt = if (escalateBackoff) attempt + 1 else 0
                AppLog.d(TAG, "backoff ${delayMs}ms")
                update {
                    it.copy(
                        connected = false,
                        phase = SyncPhase.BACKOFF,
                        nextRetryInMs = delayMs,
                        retryAtMillis = clock() + delayMs,
                    )
                }
                if (awaitBackoffOrNetworkChange(delayMs, networkChanges)) {
                    attempt = 0
                    AppLog.i(TAG, "network changed during backoff; retrying now")
                    update {
                        it.copy(
                            phase = SyncPhase.CONNECTING,
                            lastError = null,
                            reconnectReason = ReconnectReason.NETWORK_CHANGE,
                            nextRetryInMs = null,
                            retryAtMillis = null,
                        )
                    }
                }
            }
        } finally {
            monitorJob.cancel()
            networkChanges.close()
            AppLog.i(TAG, "loop stopped")
            update {
                it.copy(
                    running = false,
                    connected = false,
                    // A terminal error stays visible after the loop exits.
                    phase = if (it.phase == SyncPhase.ERROR) SyncPhase.ERROR else SyncPhase.STOPPED,
                    reconnectReason = null,
                    nextRetryInMs = null,
                    retryAtMillis = null,
                )
            }
        }
    }

    /**
     * One connection attempt, raced against a default-network change.
     *
     * On a change the stream is cancelled and [AttemptOutcome.NetworkChanged]
     * is returned only after `join()` has completed, which means the `use`
     * blocks have already closed the connection and the transport. The next
     * stream therefore never overlaps this one, so the relay has no stale
     * stream to supersede.
     */
    private suspend fun runAttempt(
        cfg: RelaySyncConfig,
        networkChanges: ReceiveChannel<Unit>,
    ): AttemptOutcome = coroutineScope {
        val session = async {
            try {
                Result.success(
                    transportFactory(cfg).use { transport ->
                        transport.connect().use { connection -> runSession(connection) }
                    }
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
        }
        var ended: Result<Unit>? = null
        val networkChanged = select<Boolean> {
            session.onAwait { result ->
                ended = result
                false
            }
            networkChanges.onReceive { true }
        }
        if (!networkChanged) {
            return@coroutineScope AttemptOutcome.Ended(ended?.exceptionOrNull())
        }
        AppLog.i(TAG, "network changed; closing the stream before reconnecting")
        session.cancel()
        session.join()
        AttemptOutcome.NetworkChanged
    }

    /**
     * Waits for the backoff delay or a network change, whichever comes first.
     *
     * @return true when a network change woke the wait.
     */
    private suspend fun awaitBackoffOrNetworkChange(
        delayMs: Long,
        networkChanges: ReceiveChannel<Unit>,
    ): Boolean = coroutineScope {
        val timer = launch { sleeper(delayMs) }
        try {
            select {
                timer.onJoin { false }
                networkChanges.onReceive { true }
            }
        } finally {
            timer.cancel()
        }
    }

    // --- one stream -------------------------------------------------------

    /**
     * Runs one relay stream to completion (or failure). Kept internal so tests
     * can drive it against a fake in-process relay without the reconnect loop.
     */
    internal suspend fun runSession(connection: RelayConnection) = coroutineScope {
        val cfg = config()
        val phoneId = cfg.phoneIdBytes()
            ?: throw IllegalStateException("phone id is not a 16-byte hex id")
        val challenge = CompletableDeferred<Unit>()
        // Highest watermark already acknowledged on this stream, per scooter.
        val acked = HashMap<String, Long>()

        update { it.copy(phase = SyncPhase.AUTHENTICATING, connected = false) }

        val sender = launch {
            connection.send(helloFrame(phoneId))
            withTimeout(AUTH_TIMEOUT_MS) { challenge.await() }
            connection.send(authenticationFrame())
            AppLog.i(TAG, "authenticated; syncing")
            update { it.copy(phase = SyncPhase.SYNCING, connected = true) }
        }

        try {
            connection.deliveries().collect { delivery ->
                when (delivery.deliveryCase) {
                    PhoneDelivery.DeliveryCase.CHALLENGE -> challenge.complete(Unit)

                    PhoneDelivery.DeliveryCase.BATCH ->
                        handleBatch(delivery.batch, connection, acked)

                    PhoneDelivery.DeliveryCase.GAP -> handleGap(delivery.gap)

                    PhoneDelivery.DeliveryCase.DELIVERY_NOT_SET -> Unit
                }
            }
        } finally {
            sender.cancel()
            AppLog.d(TAG, "delivery stream closed")
            update { it.copy(connected = false) }
        }
    }

    private suspend fun handleBatch(
        batch: EncryptedBatch,
        connection: RelayConnection,
        acked: MutableMap<String, Long>,
    ) {
        val records = try {
            EnvelopeDecoder.decode(batch)
        } catch (error: Exception) {
            // Never acknowledge something we could not store. The relay keeps
            // the ciphertext and may redeliver it.
            AppLog.w(TAG, "batch decode failed: ${LogMasking.detail(error.message)}")
            update { it.copy(decodeErrors = it.decodeErrors + 1) }
            return
        }
        if (records.isEmpty()) {
            AppLog.d(TAG, "batch decoded to no records")
            return
        }

        // Durable first: this call commits every accepted record and the
        // advanced watermark before it returns.
        val result = store.recordBatch(records)

        AppLog.d(
            TAG,
            "batch records=${records.size} inserted=${result.inserted} " +
                "duplicates=${result.duplicates}",
        )

        update {
            it.copy(
                batchesReceived = it.batchesReceived + 1,
                recordsStored = it.recordsStored + result.inserted,
                duplicates = it.duplicates + result.duplicates,
            )
        }

        for (watermark in result.watermarks) {
            val key = Hex.encode(watermark.scooterId)
            if (watermark.throughSequence <= (acked[key] ?: 0L)) continue
            connection.send(storedAckFrame(watermark))
            acked[key] = watermark.throughSequence
            AppLog.d(
                TAG,
                "ack scooter=${key.take(8)}… through=${watermark.throughSequence}",
            )
            update {
                it.copy(
                    acksSent = it.acksSent + 1,
                    lastThroughSequence = max(it.lastThroughSequence, watermark.throughSequence),
                )
            }
        }
    }

    private fun handleGap(gap: DeliveryGap) {
        val recorded = store.recordGap(
            SyncGap(
                scooterIdHex = Hex.encode(gap.scooterId.toByteArray()),
                firstSequence = gap.firstMissingSequence,
                lastSequence = gap.lastMissingSequence,
                reason = gap.reason,
                receivedAt = clock(),
            )
        )
        AppLog.w(
            TAG,
            "gap scooter=${Hex.encode(gap.scooterId.toByteArray()).take(8)}… " +
                "${gap.firstMissingSequence}-${gap.lastMissingSequence} " +
                "reason=${LogMasking.detail(gap.reason)} recorded=$recorded",
        )
        // Advisory only: no watermark is touched here.
        update {
            it.copy(
                gapsRecorded = it.gapsRecorded + if (recorded) 1 else 0,
                gapCount = store.gapCount(),
            )
        }
    }

    // --- frames -----------------------------------------------------------

    private fun helloFrame(phoneId: ByteArray): PhoneFrame = PhoneFrame.newBuilder()
        .setHello(
            PhoneHello.newBuilder()
                .setProtocolVersion(PROTOCOL_VERSION)
                .setPhoneId(ByteString.copyFrom(phoneId))
                // TODO(security): identity_public_key is part of the pending
                // end-to-end security review. The dev relay routes on the id.
                .setIdentityPublicKey(ByteString.EMPTY)
                .build()
        )
        .build()

    private fun authenticationFrame(): PhoneFrame = PhoneFrame.newBuilder()
        .setAuthentication(
            RelayAuthentication.newBuilder()
                // TODO(security): placeholder challenge response. It proves
                // nothing; the real nonce/tag construction is pending review.
                .setChallengeResponseNonce(ByteString.copyFrom(DEV_CHALLENGE_RESPONSE))
                .build()
        )
        .build()

    private fun storedAckFrame(watermark: ScooterWatermark): PhoneFrame = PhoneFrame.newBuilder()
        .setStoredAck(
            StoredAck.newBuilder()
                .setScooterId(ByteString.copyFrom(watermark.scooterId))
                .setThroughSequence(watermark.throughSequence)
                // TODO(security): ack_authenticator is pending the end-to-end
                // security review. The relay forwards it opaquely and must not
                // be trusted for ack authenticity.
                .build()
        )
        .build()

    // --- helpers ----------------------------------------------------------

    /** Jittered exponential backoff with the reconnect floor applied. */
    internal fun retryDelayMillis(attempt: Int): Long =
        max(backoff.delayMillis(attempt), MIN_RETRY_DELAY_MS)

    private fun reconnectReasonFor(classification: SyncErrors.Classification): ReconnectReason =
        when (classification.reason) {
            SyncErrors.Reason.SUPERSEDED -> ReconnectReason.SUPERSEDED
            SyncErrors.Reason.END_OF_STREAM -> ReconnectReason.STREAM_ENDED
            else -> ReconnectReason.TRANSIENT_ERROR
        }

    private fun update(transform: (SyncStatus) -> SyncStatus) {
        _status.update(transform)
    }

    /** How one connection attempt ended. */
    private sealed class AttemptOutcome {
        /** The stream ended on its own; [error] is null for a clean end of stream. */
        data class Ended(val error: Throwable?) : AttemptOutcome()

        /** A default-network change cancelled the stream; reconnect immediately. */
        object NetworkChanged : AttemptOutcome()
    }

    companion object {
        /** Matches the relay's supported contract version (ProtocolVersions). */
        const val PROTOCOL_VERSION: Int = 1

        private const val TAG = "RelaySync"

        /**
         * DEV placeholder. No authentication construction exists yet
         * (CONTRACT_SPEC §3.5, pending security review); the development relay
         * only requires a non-empty field.
         */
        private val DEV_CHALLENGE_RESPONSE = "dev-auth-placeholder".toByteArray()

        private const val AUTH_TIMEOUT_MS = 30_000L

        /** Never reconnect faster than this, even at jitter 0. */
        private const val MIN_RETRY_DELAY_MS = 1_000L
    }
}
