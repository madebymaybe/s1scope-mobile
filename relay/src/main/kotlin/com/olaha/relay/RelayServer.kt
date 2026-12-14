package com.olaha.relay

import com.olaha.relay.config.RelayConfig
import com.olaha.relay.grpc.PhoneRelayService
import com.olaha.relay.grpc.PhoneSession
import com.olaha.relay.grpc.ScooterRelayService
import com.olaha.relay.grpc.ScooterSession
import com.olaha.relay.grpc.SessionRegistry
import com.olaha.relay.grpc.superseded
import com.olaha.relay.metrics.RelayMetrics
import com.olaha.relay.storage.SqliteRelayStore
import io.grpc.Server
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import java.net.InetSocketAddress

/** Wires the gRPC services to the store and the per-device session registries. */
class RelayServer(
    val config: RelayConfig,
    val store: SqliteRelayStore,
    val metrics: RelayMetrics = RelayMetrics(),
) {
    val scooterSessions = SessionRegistry<ScooterSession> { it.outgoing.terminate(superseded()) }
    val phoneSessions = SessionRegistry<PhoneSession> { it.outgoing.terminate(superseded()) }

    val scooterService = ScooterRelayService(store, scooterSessions, phoneSessions, config, metrics)
    val phoneService = PhoneRelayService(store, scooterSessions, phoneSessions, config, metrics)

    fun build(): Server {
        val builder = NettyServerBuilder
            .forAddress(InetSocketAddress(config.listenHost, config.listenPort))
            .maxInboundMessageSize(config.maxMessageBytes)
            .addService(scooterService)
            .addService(phoneService)
        if (config.tlsEnabled) {
            val sslContext = GrpcSslContexts
                .forServer(config.tlsCertPath!!.toFile(), config.tlsKeyPath!!.toFile())
                .build()
            builder.sslContext(sslContext)
        }
        return builder.build()
    }
}
