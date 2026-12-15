package com.s1scope.mobile.data.sync

import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.PhoneRelayGrpcKt
import io.grpc.ClientInterceptor
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.okhttp.OkHttpChannelBuilder
import io.grpc.stub.MetadataUtils
import kotlinx.coroutines.channels.Channel as CoroutineChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import java.io.Closeable

/**
 * Outbound-only transport to a sync endpoint.
 *
 * The phone is always the gRPC client: it dials the selected endpoint (the
 * scooter's local sync server or the VPS relay) and opens the phone-initiated
 * bidirectional `PhoneRelay.Connect` stream. Nothing here ever listens for an
 * inbound connection.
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
 * `x-api-key` metadata for the local scooter endpoint.
 *
 * The interceptor is created only for [SyncTransportKind.LOCAL_SCOOTER]
 * endpoints carrying a non-blank key; the relay endpoint never gets one. The
 * key exists only inside the interceptor instance and is never logged.
 */
object SyncMetadata {

    val API_KEY: Metadata.Key<String> =
        Metadata.Key.of(SyncEndpoint.API_KEY_HEADER, Metadata.ASCII_STRING_MARSHALLER)

    /** Interceptor for [endpoint], or null when no key must be attached. */
    fun interceptorFor(endpoint: SyncEndpoint): ClientInterceptor? {
        if (endpoint.kind != SyncTransportKind.LOCAL_SCOOTER) return null
        return interceptorForApiKey(endpoint.apiKey)
    }

    /** Interceptor carrying [apiKey], or null for a blank/absent key. Never logs the key. */
    fun interceptorForApiKey(apiKey: String?): ClientInterceptor? {
        val key = apiKey?.trim().orEmpty()
        if (key.isEmpty()) return null
        val headers = Metadata()
        headers.put(API_KEY, key)
        return MetadataUtils.newAttachHeadersInterceptor(headers)
    }
}

/**
 * gRPC implementation over OkHttp. Plaintext is allowed for local development;
 * [tls] switches to the platform trust store for a real deployment. TLS is
 * transport confidentiality only and does not make the endpoint trusted for
 * the authenticity of routed records.
 *
 * Construct from a [SyncEndpoint] in production code: the local endpoint gets
 * the `x-api-key` interceptor, the relay endpoint gets none.
 */
class GrpcRelayTransport private constructor(
    private val channel: ManagedChannel,
    private val ownsChannel: Boolean,
    private val interceptor: ClientInterceptor?,
) : RelayTransport {

    constructor(host: String, port: Int, tls: Boolean) : this(
        buildSyncChannel(host, port, tls), true, null,
    )

    /** [apiKey] is attached as `x-api-key` metadata when non-blank; callers pass it only for the local endpoint. */
    constructor(host: String, port: Int, tls: Boolean, apiKey: String?) : this(
        buildSyncChannel(host, port, tls), true, SyncMetadata.interceptorForApiKey(apiKey),
    )

    /** Production constructor: metadata follows the endpoint kind (local only). */
    constructor(endpoint: SyncEndpoint) : this(
        buildSyncChannel(endpoint.host, endpoint.port, endpoint.tls),
        true,
        SyncMetadata.interceptorFor(endpoint),
    )

    /** Test seam: reuse a channel the caller owns (for example in-process). */
    internal constructor(channel: ManagedChannel) : this(channel, false, null)

    /** Test seam: owned-channel equivalent with an API key interceptor attached. */
    internal constructor(channel: ManagedChannel, apiKey: String?) : this(
        channel, false, SyncMetadata.interceptorForApiKey(apiKey),
    )

    override suspend fun connect(): RelayConnection {
        val created = PhoneRelayGrpcKt.PhoneRelayCoroutineStub(channel)
        val stub = interceptor?.let { created.withInterceptors(it) } ?: created
        return GrpcRelayConnection(stub)
    }

    override fun close() {
        if (ownsChannel) channel.shutdownNow()
    }
}

private fun buildSyncChannel(host: String, port: Int, tls: Boolean): ManagedChannel =
    OkHttpChannelBuilder.forAddress(host, port).apply {
        if (tls) useTransportSecurity() else usePlaintext()
    }.build()

private class GrpcRelayConnection(
    stub: PhoneRelayGrpcKt.PhoneRelayCoroutineStub,
) : RelayConnection {
    // Bounded: a stalled stream backpressures the sender instead of growing
    // without limit.
    private val outgoing = CoroutineChannel<PhoneFrame>(capacity = OUTGOING_CAPACITY)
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
