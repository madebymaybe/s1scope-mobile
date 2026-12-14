package com.s1scope.mobile.data.sync

import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.PhoneRelayGrpcKt
import io.grpc.ManagedChannel
import io.grpc.okhttp.OkHttpChannelBuilder
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import java.io.Closeable

/**
 * Outbound-only transport to the relay.
 *
 * The phone is always the gRPC client: it dials the relay and opens the
 * phone-initiated bidirectional `PhoneRelay.Connect` stream. Nothing here ever
 * listens for an inbound connection.
 */
interface RelayTransport : Closeable {
    suspend fun connect(): RelayConnection

    override fun close() {}
}

/** One open `PhoneRelay.Connect` stream. */
interface RelayConnection : Closeable {
    suspend fun send(frame: PhoneFrame)

    /** Response flow. Collecting it starts the RPC and ends when the stream ends. */
    fun deliveries(): Flow<PhoneDelivery>

    override fun close()
}

/**
 * gRPC implementation over OkHttp. Plaintext is allowed for local development;
 * [tls] switches to the platform trust store for a real deployment. TLS is
 * transport confidentiality only and does not make the relay trusted for the
 * authenticity of routed records.
 */
class GrpcRelayTransport private constructor(
    private val channel: ManagedChannel,
    private val ownsChannel: Boolean,
) : RelayTransport {

    constructor(host: String, port: Int, tls: Boolean) : this(
        OkHttpChannelBuilder.forAddress(host, port).apply {
            if (tls) useTransportSecurity() else usePlaintext()
        }.build(),
        true,
    )

    /** Test seam: reuse a channel the caller owns (for example in-process). */
    internal constructor(channel: ManagedChannel) : this(channel, false)

    override suspend fun connect(): RelayConnection =
        GrpcRelayConnection(PhoneRelayGrpcKt.PhoneRelayCoroutineStub(channel))

    override fun close() {
        if (ownsChannel) channel.shutdownNow()
    }
}

private class GrpcRelayConnection(
    stub: PhoneRelayGrpcKt.PhoneRelayCoroutineStub,
) : RelayConnection {
    // Bounded: a stalled stream backpressures the sender instead of growing
    // without limit.
    private val outgoing = Channel<PhoneFrame>(capacity = OUTGOING_CAPACITY)
    private val incoming: Flow<PhoneDelivery> = stub.connect(outgoing.consumeAsFlow())

    override suspend fun send(frame: PhoneFrame) {
        outgoing.send(frame)
    }

    override fun deliveries(): Flow<PhoneDelivery> = incoming

    override fun close() {
        outgoing.close()
    }

    companion object {
        private const val OUTGOING_CAPACITY = 32
    }
}
