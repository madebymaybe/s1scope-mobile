package com.s1scope.mobile.data.sync

import com.google.protobuf.ByteString
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.RelayChallenge
import io.grpc.Status
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import kotlin.coroutines.ContinuationInterceptor

/**
 * Drives the real reconnect loop against a fake transport and a fake network
 * monitor, so the ordering guarantees (close before reconnect) and the backoff
 * reset are exercised without gRPC or real delays.
 */
class RelayReconnectTest {

    private val config = RelaySyncConfig(
        host = "fake-relay",
        port = 1,
        enabled = true,
        phoneIdHex = "00112233445566778899aabbccddeeff",
    )

    @Test(timeout = 10_000)
    fun `network change closes the stream before reconnecting`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val opened = Channel<Unit>(Channel.UNLIMITED)
        val monitor = FakeNetworkMonitor()
        val client = client(events, monitor = monitor, opened = opened)
        val scope = testScope()

        try {
            assertTrue(client.start(scope))
            withTimeout(TIMEOUT_MS) { opened.receive() }

            monitor.emit()
            withTimeout(TIMEOUT_MS) { opened.receive() }

            assertEquals("exactly one reconnect", 2, events.count { it == "connect" })
            val secondConnect = events.indexOfLast { it == "connect" }
            val connectionClose = events.indexOf("connection-close")
            val transportClose = events.indexOf("transport-close")
            assertTrue("the connection was closed", connectionClose in 1 until secondConnect)
            assertTrue("the transport was closed", transportClose in 1 until secondConnect)
            assertTrue(
                "the old stream ended before the new one connected",
                events.indexOf("stream-cancelled") in 1 until secondConnect,
            )
        } finally {
            client.stop()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test(timeout = 10_000)
    fun `network change resets the backoff to the minimum`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val monitor = FakeNetworkMonitor()
        val delays = Channel<Long>(Channel.UNLIMITED)
        val gate = Channel<Unit>(Channel.UNLIMITED)
        val client = RelaySyncClient(
            store = InMemorySyncStore(),
            config = { config },
            transportFactory = {
                FakeTransport(events, failWith = Status.UNAVAILABLE.asException())
            },
            // Jitter 1.0 makes the exponential steps exact: 1s, 2s, 4s...
            backoff = Backoff(baseMillis = 1_000, capMillis = 30_000) { 1.0 },
            sleeper = { delayMs ->
                delays.send(delayMs)
                gate.receive()
            },
            dispatcher = coroutineContext.testDispatcher(),
            networkMonitor = monitor,
        )
        val scope = testScope()

        try {
            assertTrue(client.start(scope))
            assertEquals(1_000L, withTimeout(TIMEOUT_MS) { delays.receive() })

            gate.send(Unit) // let the second attempt fail
            assertEquals(2_000L, withTimeout(TIMEOUT_MS) { delays.receive() })

            // The loop is now asleep in the backoff wait; a switch must wake it
            // and the next failure must start from the minimum again.
            monitor.emit()
            assertEquals(1_000L, withTimeout(TIMEOUT_MS) { delays.receive() })
        } finally {
            client.stop()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test(timeout = 10_000)
    fun `stopping the client closes the open stream`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val opened = Channel<Unit>(Channel.UNLIMITED)
        val closed = Channel<Unit>(Channel.UNLIMITED)
        val client = client(events, opened = opened, closed = closed)
        val scope = testScope()

        try {
            assertTrue(client.start(scope))
            withTimeout(TIMEOUT_MS) { opened.receive() }

            client.stop()

            withTimeout(TIMEOUT_MS) { closed.receive() }
            assertTrue(events.contains("connection-close"))
            assertTrue(events.contains("stream-cancelled"))
        } finally {
            client.stop()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    // --- harness ----------------------------------------------------------

    private fun CoroutineScope.client(
        events: MutableList<String>,
        monitor: NetworkMonitor = NetworkMonitor.None,
        opened: Channel<Unit>? = null,
        closed: Channel<Unit>? = null,
    ): RelaySyncClient = RelaySyncClient(
        store = InMemorySyncStore(),
        config = { config },
        transportFactory = { FakeTransport(events, opened = opened, closed = closed) },
        dispatcher = coroutineContext.testDispatcher(),
        networkMonitor = monitor,
    )

    private fun CoroutineScope.testScope(): CoroutineScope =
        CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))

    private fun kotlin.coroutines.CoroutineContext.testDispatcher(): CoroutineDispatcher =
        this[ContinuationInterceptor] as CoroutineDispatcher

    companion object {
        private const val TIMEOUT_MS = 5_000L
    }
}

/** Network monitor whose changes the test emits on demand. */
private class FakeNetworkMonitor(initialKind: DefaultNetworkKind = DefaultNetworkKind.UNKNOWN) : NetworkMonitor {
    private val changes = Channel<Unit>(Channel.UNLIMITED)

    @Volatile
    var kind: DefaultNetworkKind = initialKind

    override fun changes(): Flow<Unit> = changes.receiveAsFlow()

    override fun currentKind(): DefaultNetworkKind = kind

    fun emit() {
        changes.trySend(Unit)
    }
}

/** Records every lifecycle event so the test can assert their order. */
private class FakeTransport(
    private val events: MutableList<String>,
    private val opened: Channel<Unit>? = null,
    private val closed: Channel<Unit>? = null,
    private val failWith: Throwable? = null,
) : RelayTransport {

    override suspend fun connect(): RelayConnection {
        events += "connect"
        failWith?.let { throw it }
        return FakeConnection(events, opened)
    }

    override fun close() {
        events += "transport-close"
        closed?.trySend(Unit)
    }
}

/** Emits a challenge and then stays open until cancelled or closed. */
private class FakeConnection(
    private val events: MutableList<String>,
    private val opened: Channel<Unit>?,
) : RelayConnection {

    override suspend fun send(frame: PhoneFrame) {
        events += "send:${frame.frameCase.name}"
    }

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
        events += if (cause == null) "stream-complete" else "stream-cancelled"
    }

    override fun close() {
        events += "connection-close"
    }
}
