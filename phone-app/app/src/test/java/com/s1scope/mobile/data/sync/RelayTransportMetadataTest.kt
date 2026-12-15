package com.s1scope.mobile.data.sync

import com.google.protobuf.ByteString
import com.olaha.sync.v1.PhoneDelivery
import com.olaha.sync.v1.PhoneFrame
import com.olaha.sync.v1.PhoneHello
import com.olaha.sync.v1.PhoneRelayGrpcKt
import com.olaha.sync.v1.RelayChallenge
import io.grpc.Channel
import io.grpc.ClientCall
import io.grpc.ClientInterceptor
import io.grpc.ForwardingClientCall
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.MethodDescriptor
import io.grpc.CallOptions
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Collections

/**
 * The `x-api-key` metadata contract: attached for the local scooter endpoint,
 * absent for the relay. Proven three ways: the interceptor factory's kind
 * guard, and end-to-end over an in-process channel captured just before the
 * (fake) transport.
 */
class RelayTransportMetadataTest {

    @Test
    fun `interceptor exists only for a local endpoint with a key`() {
        val local = SyncEndpoint(
            kind = SyncTransportKind.LOCAL_SCOOTER,
            host = "192.168.29.93",
            port = SyncEndpoint.LOCAL_SYNC_PORT,
            tls = false,
            apiKey = "secret-key",
        )
        val relayWithKeyAnyway = SyncEndpoint(
            kind = SyncTransportKind.RELAY,
            host = "95.135.166.158",
            port = 50051,
            tls = true,
            apiKey = "secret-key",
        )
        val localWithoutKey = local.copy(apiKey = null)

        assertNotNull(SyncMetadata.interceptorFor(local))
        assertNull("the relay kind must never get the key", SyncMetadata.interceptorFor(relayWithKeyAnyway))
        assertNull(SyncMetadata.interceptorFor(localWithoutKey))
        assertNull(SyncMetadata.interceptorForApiKey(""))
        assertNull(SyncMetadata.interceptorForApiKey(null))
    }

    @Test(timeout = 15_000)
    fun `local transport sends x-api-key and relay transport sends none`() {
        val captured = Collections.synchronizedList(mutableListOf<String?>())
        metadataTest(captured) { channel ->
            GrpcRelayTransport(channel, "local-secret").connect().use { connection ->
                connection.send(helloFrame())
                connection.deliveries().take(1).collect()
            }
            GrpcRelayTransport(channel).connect().use { connection ->
                connection.send(helloFrame())
                connection.deliveries().take(1).collect()
            }
        }

        assertEquals("local call carries the key", "local-secret", captured[0])
        assertNull("relay call carries no key", captured[1])
    }

    // --- harness ----------------------------------------------------------

    private fun metadataTest(
        captured: MutableList<String?>,
        block: suspend (ManagedChannel) -> Unit,
    ) = runBlocking {
        val name = InProcessServerBuilder.generateName()
        val server = InProcessServerBuilder.forName(name)
            .addService(ChallengeOnlyRelay())
            .build()
            .start()
        val channel = InProcessChannelBuilder.forName(name)
            .intercept(CapturingInterceptor(captured))
            .build()
        try {
            block(channel)
        } finally {
            channel.shutdownNow()
            server.shutdownNow()
        }
    }

    private fun helloFrame(): PhoneFrame = PhoneFrame.newBuilder()
        .setHello(
            PhoneHello.newBuilder()
                .setProtocolVersion(RelaySyncClient.PROTOCOL_VERSION)
                .setPhoneId(ByteString.copyFrom(ByteArray(16)))
                .build()
        )
        .build()

    /** Records the `x-api-key` header of every call it sees, then forwards unchanged. */
    private class CapturingInterceptor(
        private val captured: MutableList<String?>,
    ) : ClientInterceptor {

        override fun <ReqT, RespT> interceptCall(
            method: MethodDescriptor<ReqT, RespT>,
            callOptions: CallOptions,
            next: Channel,
        ): ClientCall<ReqT, RespT> =
            object : ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                next.newCall(method, callOptions),
            ) {
                override fun start(
                    responseListener: ClientCall.Listener<RespT>,
                    headers: Metadata,
                ) {
                    captured += headers.get(SyncMetadata.API_KEY)
                    super.start(responseListener, headers)
                }
            }
    }

    /** Answers every Hello with a challenge so the client call completes one delivery. */
    private class ChallengeOnlyRelay : PhoneRelayGrpcKt.PhoneRelayCoroutineImplBase() {

        override fun connect(requests: Flow<PhoneFrame>): Flow<PhoneDelivery> = channelFlow {
            val out = this
            launch {
                requests.collect { frame ->
                    if (frame.frameCase == PhoneFrame.FrameCase.HELLO) {
                        out.send(
                            PhoneDelivery.newBuilder()
                                .setChallenge(
                                    RelayChallenge.newBuilder()
                                        .setChallenge(ByteString.copyFrom(ByteArray(32)))
                                        .build()
                                )
                                .build()
                        )
                    }
                }
            }
        }
    }
}
