package com.s1scope.mobile.data.sync

import com.google.protobuf.ByteString
import com.olaha.protocol.LiveTelemetryEnvelope
import com.olaha.protocol.RelayAuth
import com.olaha.protocol.SodiumCrypto
import com.olaha.sync.v1.DeliveryGap
import com.olaha.sync.v1.EncryptedBatch
import com.olaha.sync.v1.LiveTelemetryFrame
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.PhoneHello
import com.olaha.sync.v1.RelayAuthentication
import com.olaha.sync.v1.RelayChallenge
import com.olaha.sync.v1.StoredAck
import com.s1scope.mobile.data.StateParser
import org.json.JSONObject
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import java.io.IOException
import kotlin.math.max

/**
 * A sync endpoint did not finish connect + hello + challenge + authentication
 * within its pre-auth budget ([SyncEndpoint.preAuthTimeoutMs]). An [IOException]
 * so [SyncErrors] classifies it transient (unreachable endpoint): the loop
 * demotes the endpoint and falls back immediately when another candidate
 * exists. Never carries endpoint secrets.
 */
class SyncPreAuthTimeoutException(message: String) : IOException(message)

/**
 * Phone half of the sync pipeline: node -> scooter-local server or relay -> phone.
 *
 * Responsibilities:
 * - Pick a [SyncEndpoint] through [SyncEndpointPolicy] (see [endpointInputs]):
 *   the scooter's local sync server first when a LAN host and API key are
 *   saved and "prefer local sync" is on, otherwise the configured relay. A
 *   local endpoint that is unreachable, has local sync disabled, or rejects
 *   the key is demoted and the relay is tried instead; once a session
 *   authenticates it sticks to that endpoint until it disconnects. Selection
 *   is re-evaluated on network changes and discovery updates.
 * - Keep the phone-initiated `PhoneRelay.Connect` stream open: `PhoneHello`,
 *   the authentication placeholder, then deliveries.
 * - Decode each `EncryptedBatch` with the protocol's dev envelope, dedupe by
 *   (scooter_id, sequence) through the durable ledger, and acknowledge the
 *   contiguous stored watermark only after the store has committed. The store
 *   is shared across transports, so switching endpoints resumes from the same
 *   watermark and redeliveries are deduped instead of re-stored.
 * - Record advisory `DeliveryGap`s for display. A gap never advances the
 *   watermark and is never treated as terminal loss.
 * - Publish ephemeral `LiveTelemetryFrame`s (CONTRACT_SPEC §3.6, over either
 *   the local scooter or the relay endpoint) to [latestLiveState] for display
 *   only: payload v1 is decoded with [StateParser], but a live frame is never
 *   written to the store, never ride-recorded, never advances a cursor, and
 *   is never acknowledged. `latest_sequence` is informational and unused.
 * - Reconnect with jittered exponential backoff. A default-network change
 *   (Wi-Fi <-> mobile data) closes the current stream first, resets the
 *   backoff and reconnects immediately, so the endpoint never has to
 *   supersede a stale stream from this phone. Batches are processed one at a
 *   time and nothing payload-shaped (and never the API key) is logged.
 * - Stay network-aware: on a cellular-only default network the local
 *   candidate is omitted (unless live discovery proves reachability), a
 *   network change to cellular closes a local session and reselects the
 *   relay, pre-auth establishment has a per-endpoint timeout (short for
 *   local, longer for relay), and a pre-auth demotion with a remaining
 *   candidate falls back immediately with no backoff — backoff applies only
 *   once no candidate remains.
 *
 * Both endpoints are untrusted for the authenticity of the data they route
 * (ADR-0004): this client only relies on them for transport, and acks are
 * advisory until the end-to-end authenticator exists.
 */
class RelaySyncClient(
    private val store: SyncStore,
    private val config: () -> RelaySyncConfig,
    private val endpointInputs: () -> SyncEndpointInputs = {
        SyncEndpointInputs(relay = config())
    },
    private val transportFactory: (SyncEndpoint) -> RelayTransport = { endpoint ->
        GrpcRelayTransport(endpoint)
    },
    private val backoff: Backoff = Backoff(),
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val networkMonitor: NetworkMonitor = NetworkMonitor.None,
    /**
     * Emits when LAN discovery results change. A discovery update clears
     * endpoint demotions and wakes a backoff wait, but never interrupts an
     * authenticated session (stickiness ends at disconnect).
     */
    private val discoveryUpdates: Flow<Unit> = emptyFlow(),
    /**
     * Pre-auth budgets per endpoint kind; defaults mirror
     * [SyncEndpoint.preAuthTimeoutMs]. Injectable so tests can prove fast
     * local demotion + fallback without waiting real seconds.
     */
    private val localPreAuthTimeoutMs: Long = SyncEndpoint.LOCAL_PRE_AUTH_TIMEOUT_MS,
    private val relayPreAuthTimeoutMs: Long = SyncEndpoint.RELAY_PRE_AUTH_TIMEOUT_MS,
    /** Persistent phone identity; null preserves the legacy dev handshake. */
    private val identity: RelayAuth.KeyPair? = null,
) {
    private val crypto: SodiumCrypto by lazy { SodiumCrypto() }

    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private val _latestLiveState = MutableStateFlow<LiveTelemetryState?>(null)

    /**
     * The freshest ephemeral live-telemetry sample received over the sync
     * stream, or null before the first accepted frame. Display-only
     * (CONTRACT_SPEC §3.6): in-memory for this client instance, never
     * persisted, never stored in history, and never acknowledged. A sample
     * stays here after its freshness window passes — callers must check
     * [LiveTelemetryState.isFreshAt] (the UI selector does) rather than
     * treating a non-null value as live.
     */
    val latestLiveState: StateFlow<LiveTelemetryState?> = _latestLiveState.asStateFlow()

    /** Sticky/fallback memory across attempts; fresh per client (per start/stop cycle). */
    private val endpointSelector = SyncEndpointSelector()

    @Volatile
    private var job: Job? = null

    fun isRunning(): Boolean = job?.isActive == true

    /**
     * Endpoint inputs with this client's network monitor applied: a monitor
     * that knows the current kind (anything but [DefaultNetworkKind.UNKNOWN])
     * is authoritative, so a switch to cellular excludes the local candidate
     * on the very next selection even if the app-supplied inputs lag the
     * monitor. [DefaultNetworkKind.UNKNOWN] keeps the supplied inputs as-is.
     */
    internal fun effectiveInputs(): SyncEndpointInputs {
        val raw = endpointInputs()
        val kind = runCatching { networkMonitor.currentKind() }
            .getOrDefault(DefaultNetworkKind.UNKNOWN)
        return if (kind == DefaultNetworkKind.UNKNOWN) raw else raw.copy(networkKind = kind)
    }

    /** Pre-auth budget for [endpoint] (null endpoint = the relay budget, the historic default). */
    internal fun preAuthTimeoutMs(endpoint: SyncEndpoint?): Long = when (endpoint?.kind) {
        SyncTransportKind.LOCAL_SCOOTER -> localPreAuthTimeoutMs
        SyncTransportKind.RELAY, null -> relayPreAuthTimeoutMs
    }

    private fun preAuthTimeoutException(endpoint: SyncEndpoint?, timeoutMs: Long) =
        SyncPreAuthTimeoutException(
            "sync pre-authentication timed out after ${timeoutMs}ms " +
                "(${endpoint?.kind?.label ?: "relay"} endpoint did not answer hello/challenge)",
        )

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
        val inputs = effectiveInputs()
        val candidates = SyncEndpointPolicy.candidates(inputs)
        if (candidates.isEmpty()) {
            AppLog.i(TAG, "start skipped: no local scooter or relay endpoint is configured")
            update {
                it.copy(
                    running = false,
                    connected = false,
                    phase = SyncPhase.DISABLED,
                    transportKind = null,
                    endpointHost = null,
                    endpointPort = null,
                )
            }
            return false
        }
        val supervisor = SupervisorJob(scope.coroutineContext[Job])
        val childScope = CoroutineScope(
            scope.coroutineContext + supervisor + CoroutineName("relay-sync")
        )
        AppLog.i(
            TAG,
            "start transport=${candidates.first().displayLabel()} tls=${candidates.first().tls} " +
                "candidates=${candidates.map { it.displayLabel() }} " +
                "phone=${inputs.relay.phoneIdHex.take(8)}…",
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
                transportKind = null,
                endpointHost = null,
                endpointPort = null,
            )
        }
        // Conflated: a burst of callbacks (for example onLost + onAvailable for
        // one switch) collapses into a single "something changed".
        val networkChanges = Channel<Unit>(Channel.CONFLATED)
        val discoveryChanges = Channel<Unit>(Channel.CONFLATED)
        val monitorJob = launch {
            try {
                networkMonitor.changes().collect { networkChanges.trySend(Unit) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.w(TAG, "network monitor stopped: ${error.javaClass.simpleName}")
            }
        }
        val discoveryJob = launch {
            try {
                discoveryUpdates.collect {
                    // A discovery update re-evaluates preferences for the next
                    // selection. An authenticated session is not interrupted:
                    // selection only re-runs after it disconnects.
                    endpointSelector.onReevaluation()
                    discoveryChanges.trySend(Unit)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.w(TAG, "discovery updates stopped: ${error.javaClass.simpleName}")
            }
        }
        var attempt = 0
        try {
            while (currentCoroutineContext().isActive) {
                val inputs = effectiveInputs()
                if (SyncEndpointPolicy.candidates(inputs).isEmpty()) {
                    AppLog.i(TAG, "loop stopping: no sync endpoint is configured any more")
                    update {
                        it.copy(
                            phase = SyncPhase.DISABLED,
                            connected = false,
                            transportKind = null,
                            endpointHost = null,
                            endpointPort = null,
                        )
                    }
                    return
                }
                val endpoint = endpointSelector.select(inputs)
                if (endpoint == null) {
                    // Every candidate failed before authenticating this round
                    // (for example the scooter is away and the relay is down).
                    // Back off, then start a fresh round from the preferred
                    // endpoint instead of spinning on demoted endpoints.
                    val delayMs = retryDelayMillis(attempt)
                    attempt += 1
                    AppLog.d(TAG, "all endpoints unavailable this round; backoff ${delayMs}ms")
                    update {
                        it.copy(
                            connected = false,
                            phase = SyncPhase.BACKOFF,
                            nextRetryInMs = delayMs,
                            retryAtMillis = clock() + delayMs,
                        )
                    }
                    when (awaitBackoffOrTrigger(delayMs, networkChanges, discoveryChanges)) {
                        Wake.NETWORK -> {
                            endpointSelector.onReevaluation()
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

                        Wake.DISCOVERY -> {
                            attempt = 0
                            AppLog.i(TAG, "discovery changed during backoff; retrying now")
                            update {
                                it.copy(
                                    phase = SyncPhase.CONNECTING,
                                    lastError = null,
                                    reconnectReason = ReconnectReason.DISCOVERY_CHANGED,
                                    nextRetryInMs = null,
                                    retryAtMillis = null,
                                )
                            }
                        }

                        Wake.TIMER -> endpointSelector.resetUnavailable()
                    }
                    continue
                }

                updateTransport(endpoint)
                var escalateBackoff = false
                var demotedPreAuth = false
                var immediateFallback: SyncEndpoint? = null
                when (val outcome = runAttempt(endpoint, networkChanges)) {
                    AttemptOutcome.NetworkChanged -> {
                        endpointSelector.onDisconnected(endpoint)
                        endpointSelector.onReevaluation()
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
                        val authenticated = outcome.authenticated
                        if (error == null) {
                            // A stream that ended cleanly still reconnects, but
                            // does not escalate the backoff. One that ended
                            // before authenticating (local sync disabled, the
                            // scooter went away) is demoted so the fallback
                            // endpoint is tried next.
                            if (authenticated) {
                                endpointSelector.onDisconnected(endpoint)
                            } else {
                                endpointSelector.onPreAuthFailure(endpoint)
                                demotedPreAuth = true
                            }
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
                                    "transport=${endpoint.displayLabel()} " +
                                    "consecutive=${_status.value.consecutiveFailures + 1}",
                            )
                            if (authenticated && classification.kind != SyncErrors.Kind.TERMINAL) {
                                // Proven endpoint, transient drop: not demoted.
                                endpointSelector.onDisconnected(endpoint)
                            } else {
                                // Pre-auth failure, or a terminal rejection by
                                // this endpoint: demote it for fallback.
                                endpointSelector.onPreAuthFailure(endpoint)
                                demotedPreAuth = true
                            }
                            if (classification.kind == SyncErrors.Kind.TERMINAL) {
                                val fallback = endpointSelector.select(effectiveInputs())
                                if (fallback == null) {
                                    AppLog.w(TAG, "terminal sync error; stopping the loop")
                                    updateTransport(endpoint)
                                    update {
                                        it.copy(
                                            connected = false,
                                            phase = SyncPhase.ERROR,
                                            lastError = terminalMessage(endpoint, classification),
                                            reconnectReason = null,
                                            consecutiveFailures = it.consecutiveFailures + 1,
                                            nextRetryInMs = null,
                                            retryAtMillis = null,
                                        )
                                    }
                                    return
                                }
                                AppLog.w(
                                    TAG,
                                    "endpoint rejected this phone; falling back to " +
                                        fallback.displayLabel(),
                                )
                                immediateFallback = fallback
                                update {
                                    it.copy(
                                        connected = false,
                                        lastError = null,
                                        reconnectReason = ReconnectReason.TRANSIENT_ERROR,
                                        consecutiveFailures = it.consecutiveFailures + 1,
                                    )
                                }
                                escalateBackoff = true
                            } else {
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
                }
                if (demotedPreAuth) {
                    // This endpoint never authenticated (unreachable local
                    // LAN address, timeout, rejection): try the next
                    // candidate now instead of sleeping in backoff first.
                    // Backoff below applies only when no candidate remains;
                    // the all-unavailable branch above then resets the round.
                    val fallback = immediateFallback ?: endpointSelector.select(effectiveInputs())
                    if (fallback != null) {
                        AppLog.i(
                            TAG,
                            "pre-auth failure demoted ${endpoint.displayLabel()}; " +
                                "falling back immediately to ${fallback.displayLabel()} (no backoff)",
                        )
                        update {
                            it.copy(
                                connected = false,
                                phase = SyncPhase.CONNECTING,
                                lastError = null,
                                nextRetryInMs = null,
                                retryAtMillis = null,
                            )
                        }
                        continue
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
                when (awaitBackoffOrTrigger(delayMs, networkChanges, discoveryChanges)) {
                    Wake.NETWORK -> {
                        endpointSelector.onReevaluation()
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

                    Wake.DISCOVERY -> {
                        attempt = 0
                        AppLog.i(TAG, "discovery changed during backoff; retrying now")
                        update {
                            it.copy(
                                phase = SyncPhase.CONNECTING,
                                lastError = null,
                                reconnectReason = ReconnectReason.DISCOVERY_CHANGED,
                                nextRetryInMs = null,
                                retryAtMillis = null,
                            )
                        }
                    }

                    Wake.TIMER -> Unit
                }
            }
        } finally {
            monitorJob.cancel()
            discoveryJob.cancel()
            networkChanges.close()
            discoveryChanges.close()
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
     * One connection attempt to [endpoint], raced against a default-network
     * change and the endpoint's pre-auth budget. Discovery updates
     * deliberately do not race the session: an authenticated endpoint stays
     * sticky until it disconnects.
     *
     * The pre-auth timer starts before `transportFactory`/`connect()`, so it
     * covers dialling as well as the hello/challenge exchange inside
     * [runSession] (which applies the same budget to its sender). On expiry
     * the session is cancelled and joined, and the attempt ends as a
     * transient [SyncPreAuthTimeoutException] failure, unauthenticated, so
     * the loop demotes this endpoint and falls back immediately.
     *
     * On a network change the stream is cancelled and
     * [AttemptOutcome.NetworkChanged] is returned only after `join()` has
     * completed, which means the `use` blocks have already closed the
     * connection and the transport. The next stream therefore never overlaps
     * this one, so the endpoint has no stale stream to supersede — and the
     * next selection re-reads the network kind, so a switch to cellular
     * reselects the relay instead of the local endpoint.
     */
    private suspend fun runAttempt(
        endpoint: SyncEndpoint,
        networkChanges: ReceiveChannel<Unit>,
    ): AttemptOutcome = coroutineScope {
        val timeoutMs = preAuthTimeoutMs(endpoint).coerceAtLeast(1L)
        val authenticatedLatch = CompletableDeferred<Unit>()
        val session = async {
            try {
                Result.success(
                    transportFactory(endpoint).use { transport ->
                        transport.connect().use { connection ->
                            runSession(connection, endpoint) { authenticatedLatch.complete(Unit) }
                        }
                    }
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
        }
        val preAuthTimer = async {
            delay(timeoutMs)
            Unit
        }
        var ended: Result<Unit>? = null
        // Phase 1: until authentication, the session races a network change
        // and the pre-auth deadline.
        val first = select<Int> {
            session.onAwait { result ->
                ended = result
                0
            }
            networkChanges.onReceive { 1 }
            authenticatedLatch.onAwait { 2 }
            preAuthTimer.onAwait { 3 }
        }
        when (first) {
            0 -> {
                preAuthTimer.cancel()
                return@coroutineScope AttemptOutcome.Ended(
                    ended?.exceptionOrNull(),
                    authenticatedLatch.isCompleted,
                )
            }

            1 -> {
                preAuthTimer.cancel()
                AppLog.i(TAG, "network changed; closing the stream before reconnecting")
                session.cancel()
                session.join()
                return@coroutineScope AttemptOutcome.NetworkChanged
            }

            3 -> {
                if (!authenticatedLatch.isCompleted) {
                    AppLog.w(
                        TAG,
                        "pre-auth timed out after ${timeoutMs}ms " +
                            "transport=${endpoint.displayLabel()}; demoting for fallback",
                    )
                    session.cancel()
                    session.join()
                    return@coroutineScope AttemptOutcome.Ended(
                        preAuthTimeoutException(endpoint, timeoutMs),
                        authenticated = false,
                    )
                }
                // Authentication won the race at the deadline: fall through
                // to the authenticated phase below.
            }
        }
        // Phase 2: authenticated — the pre-auth timer no longer applies; the
        // session races only a network change.
        preAuthTimer.cancel()
        var endedAfterAuth: Result<Unit>? = null
        val networkChanged = select<Boolean> {
            session.onAwait { result ->
                endedAfterAuth = result
                false
            }
            networkChanges.onReceive { true }
        }
        if (!networkChanged) {
            return@coroutineScope AttemptOutcome.Ended(
                endedAfterAuth?.exceptionOrNull(),
                authenticatedLatch.isCompleted,
            )
        }
        AppLog.i(TAG, "network changed; closing the stream before reconnecting")
        session.cancel()
        session.join()
        AttemptOutcome.NetworkChanged
    }

    /** What woke a backoff wait. */
    private enum class Wake { TIMER, NETWORK, DISCOVERY }

    /**
     * Waits for the backoff delay or a re-evaluation trigger (network change
     * or discovery update), whichever comes first.
     */
    private suspend fun awaitBackoffOrTrigger(
        delayMs: Long,
        networkChanges: ReceiveChannel<Unit>,
        discoveryChanges: ReceiveChannel<Unit>,
    ): Wake = coroutineScope {
        val timer = launch { sleeper(delayMs) }
        try {
            select {
                timer.onJoin { Wake.TIMER }
                networkChanges.onReceive { Wake.NETWORK }
                discoveryChanges.onReceive { Wake.DISCOVERY }
            }
        } finally {
            timer.cancel()
        }
    }

    // --- one stream -------------------------------------------------------

    /**
     * Runs one sync stream to completion (or failure). Kept internal so tests
     * can drive it against a fake in-process endpoint without the reconnect
     * loop. [endpoint], when given, is published to the status and marked
     * sticky in the selector once the session authenticates; the shared
     * [store] watermark is used regardless of transport. Establishing the
     * session (hello send, challenge, authentication send) is bounded by the
     * endpoint's pre-auth budget and fails with [SyncPreAuthTimeoutException]
     * when the endpoint never answers.
     */
    internal suspend fun runSession(
        connection: RelayConnection,
        endpoint: SyncEndpoint? = null,
        onAuthenticated: () -> Unit = {},
    ) = coroutineScope {
        val cfg = config()
        val phoneId = cfg.phoneIdBytes()
            ?: throw IllegalStateException("phone id is not a 16-byte hex id")
        if (endpoint != null) updateTransport(endpoint)
        val challenge = CompletableDeferred<RelayChallenge>()
        // Highest watermark already acknowledged on this stream, per scooter.
        // Fresh per stream/transport: the durable store watermark decides
        // what is acked, so a redelivery after a transport switch is acked
        // (idempotently) only after it is stored/deduped again.
        val acked = HashMap<String, Long>()
        // Highest last_sequence this endpoint has delivered on this stream,
        // per scooter. Mirrors the relay's delivered ceiling (the MAX over
        // its deliveries table), so acks never pass what it has sent here.
        val deliveredCeiling = HashMap<String, Long>()

        update { it.copy(phase = SyncPhase.AUTHENTICATING, connected = false) }

        // The pre-auth budget covers the whole establishment: the hello send
        // (which can hang queued against an unreachable endpoint, not just
        // the challenge wait), the challenge, and the authentication send.
        // Sender and receiver report through deferreds instead of throwing
        // into the scope, so a sender timeout deterministically aborts the
        // session even when the delivery flow itself never emits or ends —
        // and surfaces as a transient SyncPreAuthTimeoutException, not as a
        // cancellation of the reconnect loop.
        val timeoutMs = preAuthTimeoutMs(endpoint).coerceAtLeast(1L)
        val senderResult = CompletableDeferred<Result<Unit>>()
        val sender = launch {
            try {
                withTimeout(timeoutMs) {
                    connection.send(helloFrame(phoneId))
                    val issuedChallenge = challenge.await()
                    connection.send(authenticationFrame(issuedChallenge, cfg, endpoint))
                }
                AppLog.i(TAG, "authenticated; syncing")
                if (endpoint != null) endpointSelector.onAuthenticated(endpoint)
                onAuthenticated()
                update { it.copy(phase = SyncPhase.SYNCING, connected = true) }
                senderResult.complete(Result.success(Unit))
            } catch (timeout: TimeoutCancellationException) {
                senderResult.complete(
                    Result.failure(preAuthTimeoutException(endpoint, timeoutMs)),
                )
            } catch (cancelled: CancellationException) {
                senderResult.completeExceptionally(cancelled)
                throw cancelled
            } catch (error: Exception) {
                senderResult.complete(Result.failure(error))
            }
        }

        val receiverResult = CompletableDeferred<Result<Unit>>()
        val receiver = launch {
            try {
                connection.deliveries().collect { delivery ->
                    when (delivery.deliveryCase) {
                        PhoneDelivery.DeliveryCase.CHALLENGE -> challenge.complete(delivery.challenge)

                        PhoneDelivery.DeliveryCase.BATCH ->
                            handleBatch(delivery.batch, connection, acked, deliveredCeiling)

                        PhoneDelivery.DeliveryCase.GAP -> handleGap(delivery.gap)

                        PhoneDelivery.DeliveryCase.LIVE_TELEMETRY ->
                            handleLiveTelemetry(delivery.liveTelemetry, endpoint)

                        PhoneDelivery.DeliveryCase.DELIVERY_NOT_SET -> Unit
                    }
                }
                receiverResult.complete(Result.success(Unit))
            } catch (cancelled: CancellationException) {
                receiverResult.completeExceptionally(cancelled)
                throw cancelled
            } catch (error: Exception) {
                receiverResult.complete(Result.failure(error))
            }
        }

        try {
            val senderFinishedFirst = select<Boolean> {
                senderResult.onAwait { true }
                receiverResult.onAwait { false }
            }
            if (senderFinishedFirst) {
                val senderError = senderResult.await().exceptionOrNull()
                if (senderError != null) {
                    receiver.cancel()
                    throw senderError
                }
                // Authenticated: the stream now runs to its own end/error.
                receiverResult.await().getOrThrow()
            } else {
                // The stream ended or failed before authentication finished.
                sender.cancel()
                receiverResult.await().getOrThrow()
            }
        } finally {
            sender.cancel()
            receiver.cancel()
            AppLog.d(TAG, "delivery stream closed")
            update { it.copy(connected = false) }
        }
    }

    private suspend fun handleBatch(
        batch: EncryptedBatch,
        connection: RelayConnection,
        acked: MutableMap<String, Long>,
        deliveredCeiling: MutableMap<String, Long>,
    ) {
        val cfg = config()
        val records = try {
            EnvelopeDecoder.decode(
                batch = batch,
                phoneIdentityPrivateKey = identity?.privateKey,
                scooterIdentityPublicKey = cfg.scooterIdentityPublicKeyBytes(),
            )
        } catch (error: Exception) {
            // Never acknowledge something we could not store. The endpoint keeps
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

        // Track this endpoint's delivered ceiling before acking: the relay
        // records MAX(last_sequence) over everything it has sent, including
        // out-of-order batches, so a hole-filling batch may legitimately ack
        // up to an earlier batch's last sequence.
        val batchScooterKey = Hex.encode(batch.scooterId.toByteArray())
        deliveredCeiling[batchScooterKey] = max(
            deliveredCeiling[batchScooterKey] ?: 0L,
            batch.lastSequence,
        )

        for (watermark in result.watermarks) {
            val key = Hex.encode(watermark.scooterId)
            // The durable watermark is global across transports and may be
            // ahead of what this endpoint has delivered (records stored via
            // local sync while the relay still holds old batches). The relay
            // only accepts acks up to its delivered ceiling, so clamp the ack
            // to this stream's ceiling; it catches up as newer batches are
            // delivered. Acking past the ceiling is rejected as invalid_ack
            // and kills the session.
            val ceiling = deliveredCeiling[key] ?: watermark.throughSequence
            val ackThrough = minOf(watermark.throughSequence, ceiling)
            if (ackThrough <= (acked[key] ?: 0L)) continue
            connection.send(
                storedAckFrame(ScooterWatermark(watermark.scooterId, ackThrough))
            )
            acked[key] = ackThrough
            AppLog.d(
                TAG,
                "ack scooter=${key.take(8)}… through=$ackThrough",
            )
            update {
                it.copy(
                    acksSent = it.acksSent + 1,
                    lastThroughSequence = max(it.lastThroughSequence, ackThrough),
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

    /**
     * One ephemeral live frame (CONTRACT_SPEC §3.6), over whichever endpoint
     * delivered it. Display only: this never calls the store, never sends a
     * `StoredAck`, and never lets the frame near ride recording. Every drop
     * path is a counter increment plus a payload-free log line — a malformed,
     * unsupported, mismatched, or stale frame must not crash the stream.
     *
     * `latest_sequence` is deliberately ignored: informational only, never a
     * watermark or an ack.
     */
    private fun handleLiveTelemetry(frame: LiveTelemetryFrame, endpoint: SyncEndpoint?) {
        val scooterIdHex = Hex.encode(frame.scooterId.toByteArray())
        if (frame.scooterId.isEmpty) {
            AppLog.w(TAG, "live telemetry ignored: empty scooter_id")
            update { it.copy(liveScooterMismatches = it.liveScooterMismatches + 1) }
            return
        }
        val receivedAtMillis = clock()
        val json = when (frame.payloadVersion) {
            LIVE_PAYLOAD_VERSION -> frame.payload.toStringUtf8()
            LiveTelemetryEnvelope.PAYLOAD_VERSION -> {
                val decrypted = decryptLivePayload(frame, scooterIdHex)
                if (decrypted == null) {
                    update { it.copy(decodeErrors = it.decodeErrors + 1) }
                    return
                }
                decrypted
            }
            else -> {
                AppLog.w(
                    TAG,
                    "live telemetry ignored: unsupported payload_version=" +
                        "${frame.payloadVersion} scooter=${scooterIdHex.take(8)}…",
                )
                update { it.copy(liveUnsupportedVersion = it.liveUnsupportedVersion + 1) }
                return
            }
        }
        val parsed = try {
            StateParser.parseDetailed(json)
        } catch (error: Exception) {
            // Never log the payload itself; the parser error is generic.
            AppLog.w(
                TAG,
                "live telemetry ignored: payload decode failed " +
                    "scooter=${scooterIdHex.take(8)}… ${error.javaClass.simpleName}",
            )
            update { it.copy(decodeErrors = it.decodeErrors + 1) }
            return
        }
        // The v1 state shape carries no scooter id today, so the frame's id
        // is authoritative. If a future payload does carry one, it must
        // agree with the frame that routed it here.
        payloadScooterIdHex(json)?.let { payloadIdHex ->
            if (!payloadIdHex.equals(scooterIdHex, ignoreCase = true)) {
                AppLog.w(
                    TAG,
                    "live telemetry ignored: payload scooter_id mismatch " +
                        "frame=${scooterIdHex.take(8)}… payload=${payloadIdHex.take(8)}…",
                )
                update { it.copy(liveScooterMismatches = it.liveScooterMismatches + 1) }
                return
            }
        }
        val candidate = LiveTelemetryState(
            state = parsed.state,
            sentAtMillis = frame.sentAtUnixMs,
            receivedAtMillis = receivedAtMillis,
            scooterIdHex = scooterIdHex,
            transportKind = endpoint?.kind,
        )
        if (!candidate.isFreshAt(receivedAtMillis)) {
            // Already stale on arrival (a sane sent_at older than the
            // freshness window): displaying it would show the past as live.
            AppLog.d(
                TAG,
                "live telemetry ignored: stale on arrival scooter=${scooterIdHex.take(8)}… " +
                    "sentAgeMs=${receivedAtMillis - candidate.sentAtMillis}",
            )
            update { it.copy(liveStaleIgnored = it.liveStaleIgnored + 1) }
            return
        }
        val existing = _latestLiveState.value
        if (existing != null &&
            existing.scooterIdHex.equals(scooterIdHex, ignoreCase = true) &&
            existing.isSentAtSane() && candidate.isSentAtSane() &&
            candidate.sentAtMillis < existing.sentAtMillis
        ) {
            // Latest-wins by sending time: an out-of-order older frame must
            // not replace the newer sample already on display.
            AppLog.d(TAG, "live telemetry ignored: older than the displayed sample")
            update { it.copy(liveStaleIgnored = it.liveStaleIgnored + 1) }
            return
        }
        _latestLiveState.value = candidate
        update { it.copy(liveFramesReceived = it.liveFramesReceived + 1) }
        AppLog.d(
            TAG,
            "live telemetry scooter=${scooterIdHex.take(8)}… " +
                "transport=${candidate.transportKind?.label ?: "unknown"} " +
                "fields=${parsed.presentFieldCount}",
        )
    }

    /**
     * Decrypts a v2 live frame ([LiveTelemetryEnvelope]) with the phone
     * identity key and the pinned scooter identity public key. Returns the
     * UTF-8 JSON, or null (after a payload-free log line) when the keys are
     * missing or authentication fails — the caller drops the frame as a
     * decode error and never displays unauthenticated state.
     */
    private fun decryptLivePayload(frame: LiveTelemetryFrame, scooterIdHex: String): String? {
        val cfg = config()
        val phoneKey = identity?.privateKey
        val scooterKey = cfg.scooterIdentityPublicKeyBytes()
        if (phoneKey == null || scooterKey == null) {
            AppLog.w(
                TAG,
                "live telemetry ignored: encrypted frame but identity keys are missing " +
                    "scooter=${scooterIdHex.take(8)}…",
            )
            return null
        }
        return try {
            val header = LiveTelemetryEnvelope.Header(
                payloadVersion = frame.payloadVersion,
                scooterId = frame.scooterId.toByteArray(),
                phoneId = frame.phoneId.toByteArray(),
                sentAtUnixMs = frame.sentAtUnixMs,
                latestSequence = frame.latestSequence,
            )
            val shared = crypto.x25519(phoneKey, scooterKey)
            val key = LiveTelemetryEnvelope.key(
                crypto, shared, header.scooterId, header.phoneId,
            )
            String(
                LiveTelemetryEnvelope.decrypt(crypto, header, key, frame.payload.toByteArray()),
                Charsets.UTF_8,
            )
        } catch (error: Exception) {
            AppLog.w(
                TAG,
                "live telemetry ignored: decryption failed " +
                    "scooter=${scooterIdHex.take(8)}… ${error.javaClass.simpleName}",
            )
            null
        }
    }

    /**
     * The optional scooter id carried inside a live payload, normalised to
     * contiguous lower-case hex, or null when the payload names none (the
     * v1 `GET /api/v1/state` shape has no such field). Only the id is read;
     * the payload values themselves are never logged.
     */
    private fun payloadScooterIdHex(json: String): String? {
        val raw = try {
            val obj = JSONObject(json)
            obj.optString("scooter_id").ifBlank { obj.optString("scooterId") }
        } catch (_: Exception) {
            return null
        }
        val normalized = raw.trim().lowercase()
            .filter { it != ':' && it != '-' && !it.isWhitespace() }
        return normalized.takeIf { it.isNotEmpty() }
    }

    // --- frames -----------------------------------------------------------

    private fun helloFrame(phoneId: ByteArray): PhoneFrame = PhoneFrame.newBuilder()
        .setHello(
            PhoneHello.newBuilder()
                .setProtocolVersion(PROTOCOL_VERSION)
                .setPhoneId(ByteString.copyFrom(phoneId))
                .setIdentityPublicKey(
                    identity?.publicKey?.let(ByteString::copyFrom) ?: ByteString.EMPTY,
                )
                .build()
        )
        .build()

    private fun authenticationFrame(
        challenge: RelayChallenge,
        cfg: RelaySyncConfig,
        endpoint: SyncEndpoint?,
    ): PhoneFrame {
        val relayPublicKey = cfg.relayPublicKeyBytes()
        val keyPair = identity
        val isRelay = endpoint?.kind != SyncTransportKind.LOCAL_SCOOTER
        val authentication = if (isRelay && keyPair != null && relayPublicKey != null) {
            val (nonce, tag) = RelayAuth.deviceConfirmation(
                role = RelayAuth.ROLE_PHONE,
                deviceId = cfg.phoneIdBytes()
                    ?: throw IllegalStateException("phone id is not a 16-byte hex id"),
                devicePrivateKey = keyPair.privateKey,
                relayId = challenge.relayId.toByteArray(),
                relayPublicKey = relayPublicKey,
                challenge = challenge.challenge.toByteArray(),
            ) ?: throw IllegalStateException("relay identity proof could not be generated")
            RelayAuthentication.newBuilder()
                .setChallengeResponseNonce(ByteString.copyFrom(nonce))
                .setConfirmationTag(ByteString.copyFrom(tag))
                .build()
        } else {
            // The LAN server intentionally retains its API-key development
            // handshake. The relay placeholder is only for migration while
            // require_stream_authentication is disabled.
            RelayAuthentication.newBuilder()
                .setChallengeResponseNonce(ByteString.copyFrom(DEV_CHALLENGE_RESPONSE))
                .build()
        }
        return PhoneFrame.newBuilder().setAuthentication(authentication).build()
    }

    private fun storedAckFrame(watermark: ScooterWatermark): PhoneFrame = PhoneFrame.newBuilder()
        .setStoredAck(
            StoredAck.newBuilder()
                .setScooterId(ByteString.copyFrom(watermark.scooterId))
                .setThroughSequence(watermark.throughSequence)
                // TODO(security): ack_authenticator is pending the end-to-end
                // security review. The endpoint forwards it opaquely and must not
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

    /** Endpoint-aware terminal message; never includes technical detail or secrets. */
    private fun terminalMessage(
        endpoint: SyncEndpoint,
        classification: SyncErrors.Classification,
    ): String {
        if (endpoint.kind == SyncTransportKind.LOCAL_SCOOTER) {
            return when (classification.reason) {
                SyncErrors.Reason.REJECTED ->
                    "The local scooter rejected this phone. Check the saved scooter API key, " +
                        "and make sure local sync is enabled on the scooter."

                SyncErrors.Reason.CONFIGURATION ->
                    "The local scooter sync server does not accept this configuration. " +
                        "Make sure local sync is enabled on the scooter."

                else -> classification.userMessage ?: "Local scooter sync stopped on an error."
            }
        }
        return classification.userMessage ?: "Sync stopped on an error."
    }

    private fun updateTransport(endpoint: SyncEndpoint) {
        update {
            it.copy(
                transportKind = endpoint.kind,
                endpointHost = endpoint.host,
                endpointPort = endpoint.port,
            )
        }
    }

    private fun update(transform: (SyncStatus) -> SyncStatus) {
        _status.update(transform)
    }

    /** How one connection attempt ended. */
    private sealed class AttemptOutcome {
        /** The stream ended on its own; [error] is null for a clean end of stream. */
        data class Ended(val error: Throwable?, val authenticated: Boolean) : AttemptOutcome()

        /** A default-network change cancelled the stream; reconnect immediately. */
        object NetworkChanged : AttemptOutcome()
    }

    companion object {
        /** Matches the endpoints' supported contract version (ProtocolVersions). */
        const val PROTOCOL_VERSION: Int = 1

        /** The only live-telemetry payload version this app decodes: UTF-8 JSON shaped like `GET /api/v1/state`. */
        const val LIVE_PAYLOAD_VERSION: Int = 1

        private const val TAG = "RelaySync"

        /**
         * DEV placeholder. No authentication construction exists yet
         * (CONTRACT_SPEC §3.5, pending security review); the development
         * endpoints only require a non-empty field.
         */
        private val DEV_CHALLENGE_RESPONSE = "dev-auth-placeholder".toByteArray()

        /**
         * Relay pre-auth budget (30s, the historic single-endpoint value).
         * The local endpoint uses the shorter
         * [SyncEndpoint.LOCAL_PRE_AUTH_TIMEOUT_MS]; see [preAuthTimeoutMs].
         */
        const val AUTH_TIMEOUT_MS = SyncEndpoint.RELAY_PRE_AUTH_TIMEOUT_MS

        /** Never reconnect faster than this, even at jitter 0. */
        private const val MIN_RETRY_DELAY_MS = 1_000L
    }
}
