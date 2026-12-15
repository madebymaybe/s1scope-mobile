package com.s1scope.mobile.data.sync

import com.google.protobuf.ByteString
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.RelayChallenge
import io.grpc.Status
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import kotlin.coroutines.ContinuationInterceptor

/**
 * Drives the real reconnect loop across two candidate endpoints with fake
 * transports: local preferred, relay fallback on auth failure, local-only
 * sync when the relay is disabled, and discovery-triggered re-evaluation.
 */
class RelayEndpointFallbackTest {

    private val relayConfig = RelaySyncConfig(
        host = "95.135.166.158",
        port = 50051,
        tls = true,
        enabled = true,
        phoneIdHex = "00112233445566778899aabbccddeeff",
    )

    @Test(timeout = 10_000)
    fun `local auth rejection falls back to the relay with no key`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val recorded = Collections.synchronizedList(mutableListOf<SyncEndpoint>())
        val relayOpened = Channel<Unit>(Channel.UNLIMITED)
        val client = RelaySyncClient(
            store = InMemorySyncStore(),
            config = { relayConfig },
            endpointInputs = {
                SyncEndpointInputs(
                    relay = relayConfig,
                    discoveredLocalHost = "192.168.29.93",
                    savedLanHost = "192.168.1.9",
                    savedApiKey = "secret-key",
                )
            },
            transportFactory = { endpoint ->
                recorded += endpoint
                EndpointFakeTransport(
                    endpoint = endpoint,
                    events = events,
                    failWith = if (endpoint.kind == SyncTransportKind.LOCAL_SCOOTER) {
                        Status.UNAUTHENTICATED.withDescription("bad key").asException()
                    } else {
                        null
                    },
                    opened = relayOpened,
                )
            },
            // No real waiting: the fallback should be the next attempt.
            sleeper = {},
            dispatcher = coroutineContext.testDispatcher(),
        )
        val scope = testScope()

        try {
            assertTrue(client.start(scope))
            withTimeout(TIMEOUT_MS) { relayOpened.receive() }

            assertEquals(
                listOf("connect:LOCAL_SCOOTER", "connect:RELAY"),
                events.toList(),
            )
            val local = recorded[0]
            assertEquals("the discovered host is used", "192.168.29.93", local.host)
            assertEquals(SyncEndpoint.LOCAL_SYNC_PORT, local.port)
            assertEquals("secret-key", local.apiKey)
            val relay = recorded[1]
            assertEquals(SyncTransportKind.RELAY, relay.kind)
            assertNull("the relay endpoint must not carry the API key", relay.apiKey)
            assertEquals(
                "Relay · 95.135.166.158:50051",
                client.status.value.transportLabel,
            )
            assertEquals(SyncTransportKind.RELAY, client.status.value.transportKind)
        } finally {
            client.stop()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test(timeout = 10_000)
    fun `relay disabled but local scooter available syncs locally`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val recorded = Collections.synchronizedList(mutableListOf<SyncEndpoint>())
        val opened = Channel<Unit>(Channel.UNLIMITED)
        val disabledRelay = relayConfig.copy(enabled = false, host = "")
        val client = RelaySyncClient(
            store = InMemorySyncStore(),
            config = { disabledRelay },
            endpointInputs = {
                SyncEndpointInputs(
                    relay = disabledRelay,
                    savedLanHost = "192.168.29.93",
                    savedApiKey = "secret-key",
                )
            },
            transportFactory = { endpoint ->
                recorded += endpoint
                EndpointFakeTransport(endpoint, events, failWith = null, opened = opened)
            },
            sleeper = {},
            dispatcher = coroutineContext.testDispatcher(),
        )
        val scope = testScope()

        try {
            assertTrue("local-only sync must start", client.start(scope))
            withTimeout(TIMEOUT_MS) { opened.receive() }

            assertEquals(listOf("connect:LOCAL_SCOOTER"), events.toList())
            assertEquals("secret-key", recorded.single().apiKey)
            assertEquals(
                "Local scooter · 192.168.29.93:50052",
                client.status.value.transportLabel,
            )
        } finally {
            client.stop()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test(timeout = 10_000)
    fun `discovery update wakes the backoff and re-evaluates to the local endpoint`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val opened = Channel<Unit>(Channel.UNLIMITED)
        val delays = Channel<Long>(Channel.UNLIMITED)
        val gate = Channel<Unit>(Channel.UNLIMITED)
        val discoveryUpdates = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        var inputs = SyncEndpointInputs(relay = relayConfig)
        val client = RelaySyncClient(
            store = InMemorySyncStore(),
            config = { relayConfig },
            endpointInputs = { inputs },
            transportFactory = { endpoint ->
                EndpointFakeTransport(
                    endpoint = endpoint,
                    events = events,
                    failWith = if (endpoint.kind == SyncTransportKind.RELAY) {
                        Status.UNAVAILABLE.withDescription("relay down").asException()
                    } else {
                        null
                    },
                    opened = opened,
                )
            },
            backoff = Backoff(baseMillis = 1_000, capMillis = 30_000) { 1.0 },
            sleeper = { delayMs ->
                delays.send(delayMs)
                gate.receive()
            },
            dispatcher = coroutineContext.testDispatcher(),
            discoveryUpdates = discoveryUpdates,
        )
        val scope = testScope()

        try {
            assertTrue(client.start(scope))
            // The relay fails and the loop sleeps in its (gated) backoff.
            assertEquals(1_000L, withTimeout(TIMEOUT_MS) { delays.receive() })

            // The scooter appears on the LAN: discovery re-evaluation must
            // wake the backoff and prefer the local endpoint immediately,
            // without waiting for the gated timer.
            inputs = SyncEndpointInputs(
                relay = relayConfig,
                discoveredLocalHost = "192.168.29.93",
                savedApiKey = "secret-key",
            )
            discoveryUpdates.tryEmit(Unit)

            withTimeout(TIMEOUT_MS) { opened.receive() }
            assertEquals(
                listOf("connect:RELAY", "connect:LOCAL_SCOOTER"),
                events.toList(),
            )
            assertEquals(
                "Local scooter · 192.168.29.93:50052",
                client.status.value.transportLabel,
            )
        } finally {
            client.stop()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test(timeout = 10_000)
    fun `hanging local pre-auth times out fast and falls back to the relay with no backoff`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val relayOpened = Channel<Unit>(Channel.UNLIMITED)
        val backoffSleeps = Collections.synchronizedList(mutableListOf<Long>())
        val client = RelaySyncClient(
            store = InMemorySyncStore(),
            config = { relayConfig },
            endpointInputs = {
                SyncEndpointInputs(
                    relay = relayConfig,
                    savedLanHost = "192.168.29.93",
                    savedApiKey = "secret-key",
                )
            },
            transportFactory = { endpoint ->
                events += "connect:${endpoint.kind}"
                object : RelayTransport {
                    override suspend fun connect(): RelayConnection =
                        if (endpoint.kind == SyncTransportKind.LOCAL_SCOOTER) {
                            // Dialled but never answers: the hello send hangs
                            // and no challenge ever arrives (the cellular
                            // symptom, at loop level).
                            NeverAnswerConnection
                        } else {
                            HangingConnection(relayOpened)
                        }
                }
            },
            // Records any backoff sleep; the fallback must not sleep at all
            // while the relay candidate remains.
            sleeper = { delayMs -> backoffSleeps += delayMs },
            dispatcher = coroutineContext.testDispatcher(),
            // Shrink the production 5s local budget so the test stays quick;
            // the mechanism (timer -> demote -> immediate fallback) is the same.
            localPreAuthTimeoutMs = 300,
            relayPreAuthTimeoutMs = 5_000,
        )
        val scope = testScope()

        try {
            assertTrue(client.start(scope))
            withTimeout(TIMEOUT_MS) { relayOpened.receive() }

            assertEquals(
                listOf("connect:LOCAL_SCOOTER", "connect:RELAY"),
                events.toList(),
            )
            assertTrue(
                "fallback after a pre-auth demotion must not back off first: $backoffSleeps",
                backoffSleeps.isEmpty(),
            )
            assertEquals(
                "Relay · 95.135.166.158:50051",
                client.status.value.transportLabel,
            )
        } finally {
            client.stop()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test(timeout = 10_000)
    fun `cellular default network selects the relay without trying local`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val relayOpened = Channel<Unit>(Channel.UNLIMITED)
        // The app-supplied inputs carry no network kind; the client's monitor
        // is authoritative and must exclude the saved LAN candidate itself.
        val monitor = MutableKindNetworkMonitor(DefaultNetworkKind.CELLULAR)
        val client = RelaySyncClient(
            store = InMemorySyncStore(),
            config = { relayConfig },
            endpointInputs = {
                SyncEndpointInputs(
                    relay = relayConfig,
                    savedLanHost = "192.168.29.93",
                    savedApiKey = "secret-key",
                )
            },
            transportFactory = { endpoint ->
                EndpointFakeTransport(endpoint, events, failWith = null, opened = relayOpened)
            },
            sleeper = {},
            dispatcher = coroutineContext.testDispatcher(),
            networkMonitor = monitor,
        )
        val scope = testScope()

        try {
            assertTrue(client.start(scope))
            withTimeout(TIMEOUT_MS) { relayOpened.receive() }

            assertEquals("only the relay is dialled on cellular", listOf("connect:RELAY"), events.toList())
            assertEquals(
                "Relay · 95.135.166.158:50051",
                client.status.value.transportLabel,
            )
        } finally {
            client.stop()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test(timeout = 10_000)
    fun `network change to cellular closes the local session and reselects the relay`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val opened = Channel<Unit>(Channel.UNLIMITED)
        val monitor = MutableKindNetworkMonitor(DefaultNetworkKind.WIFI)
        val client = RelaySyncClient(
            store = InMemorySyncStore(),
            config = { relayConfig },
            endpointInputs = {
                SyncEndpointInputs(
                    relay = relayConfig,
                    savedLanHost = "192.168.29.93",
                    savedApiKey = "secret-key",
                )
            },
            transportFactory = { endpoint ->
                EndpointFakeTransport(endpoint, events, failWith = null, opened = opened)
            },
            sleeper = {},
            dispatcher = coroutineContext.testDispatcher(),
            networkMonitor = monitor,
        )
        val scope = testScope()

        try {
            assertTrue(client.start(scope))
            withTimeout(TIMEOUT_MS) { opened.receive() }
            assertEquals(
                "Local scooter · 192.168.29.93:50052",
                client.status.value.transportLabel,
            )

            // Leaving home Wi-Fi for cellular: the local stream is closed
            // first, then selection (now cellular-only) picks the relay.
            monitor.kind = DefaultNetworkKind.CELLULAR
            monitor.emit()

            withTimeout(TIMEOUT_MS) { opened.receive() }
            assertEquals(
                listOf("connect:LOCAL_SCOOTER", "connect:RELAY"),
                events.toList(),
            )
            assertEquals(
                "Relay · 95.135.166.158:50051",
                client.status.value.transportLabel,
            )
        } finally {
            client.stop()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun `no candidate endpoint keeps the client disabled`() {
        val client = RelaySyncClient(
            store = InMemorySyncStore(),
            config = { RelaySyncConfig(phoneIdHex = "00112233445566778899aabbccddeeff") },
        )

        assertFalse(client.start(CoroutineScope(Dispatchers.Unconfined)))
        assertEquals(SyncPhase.DISABLED, client.status.value.phase)
        assertNull(client.status.value.transportKind)
    }

    // --- harness ----------------------------------------------------------

    private fun CoroutineScope.testScope(): CoroutineScope =
        CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))

    private fun kotlin.coroutines.CoroutineContext.testDispatcher(): CoroutineDispatcher =
        this[ContinuationInterceptor] as CoroutineDispatcher

    companion object {
        private const val TIMEOUT_MS = 5_000L
    }
}

/** Fake transport that optionally fails connect(), else stays open on a challenge. */
private class EndpointFakeTransport(
    private val endpoint: SyncEndpoint,
    private val events: MutableList<String>,
    private val failWith: Throwable?,
    private val opened: Channel<Unit>?,
) : RelayTransport {

    override suspend fun connect(): RelayConnection {
        events += "connect:${endpoint.kind}"
        failWith?.let { throw it }
        return HangingConnection(opened)
    }
}

/** Emits a challenge and then stays open until cancelled or closed. */
private class HangingConnection(
    private val opened: Channel<Unit>?,
) : RelayConnection {

    override suspend fun send(frame: PhoneFrame) = Unit

    override fun deliveries(): Flow<PhoneDelivery> = flow {
        emit(
            PhoneDelivery.newBuilder()
                .setChallenge(
                    RelayChallenge.newBuilder()
                        .setChallenge(ByteString.copyFrom(ByteArray(32)))
                        .build()
                )
                .build()
        )
        opened?.send(Unit)
        awaitCancellation()
    }.onCompletion { cause ->
        if (cause != null) {
            // Cancellation mid-stream is the normal test teardown path.
        }
    }

    override fun close() = Unit
}

/** Network monitor with a settable kind, for cellular/network-change tests. */
private class MutableKindNetworkMonitor(initial: DefaultNetworkKind) : NetworkMonitor {
    @Volatile
    var kind: DefaultNetworkKind = initial

    private val changes = Channel<Unit>(Channel.UNLIMITED)

    override fun changes(): Flow<Unit> = changes.receiveAsFlow()

    override fun currentKind(): DefaultNetworkKind = kind

    fun emit() {
        changes.trySend(Unit)
    }
}

/** A black-holed endpoint: sends hang and no challenge ever arrives. */
private object NeverAnswerConnection : RelayConnection {

    override suspend fun send(frame: PhoneFrame) {
        awaitCancellation()
    }

    override fun deliveries(): Flow<PhoneDelivery> = flow {
        awaitCancellation()
    }

    override fun close() = Unit
}
