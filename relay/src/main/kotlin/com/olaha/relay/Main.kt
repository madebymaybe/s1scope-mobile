package com.olaha.relay

import com.olaha.relay.config.RelayConfig
import com.olaha.relay.metrics.RelayMetrics
import com.olaha.relay.storage.SqliteRelayStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

private val log = LoggerFactory.getLogger("com.olaha.relay.Main")

fun main(args: Array<String>) {
    val explicitPath: Path? = args.firstOrNull()?.let(Paths::get)
        ?: System.getenv("OLA_RELAY_CONFIG")?.takeIf { it.isNotBlank() }?.let(Paths::get)
    if (explicitPath != null && !Files.isRegularFile(explicitPath)) {
        error("relay config file not found: $explicitPath")
    }
    val configPath: Path? = explicitPath ?: Paths.get("relay.conf")
    val config = RelayConfig.load(if (configPath != null && Files.isRegularFile(configPath)) configPath else null)
    config.validateFiles()

    val store = SqliteRelayStore(config.dataDir)
    val recovery = store.recover()
    log.info("relay data dir {} recovered: {}", config.dataDir, recovery)

    val metrics = RelayMetrics()
    val relay = RelayServer(config, store, metrics)
    val server = relay.build()
    server.start()
    log.info(
        "relay listening on {}:{} (TLS {}); ttl={}h per_scooter_quota={}MiB global_cap={}MiB",
        config.listenHost,
        config.listenPort,
        if (config.tlsEnabled) "enabled" else "disabled (dev-only plaintext)",
        config.ttl.toHours(),
        config.perScooterQuotaBytes / (1024 * 1024),
        config.globalCapBytes / (1024 * 1024),
    )

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    scope.launch {
        while (isActive) {
            delay(config.reaperInterval.toMillis())
            runCatching { withContext(Dispatchers.IO) { store.expire() } }
                .onSuccess {
                    if (it.expiredBatches > 0) {
                        metrics.expiredBatches.addAndGet(it.expiredBatches.toLong())
                        metrics.expiredBytes.addAndGet(it.expiredBytes)
                        // Let connected phones see the advisory gap promptly.
                        relay.phoneSessions.all().forEach { session -> session.wake() }
                    }
                }
                .onFailure { log.warn("TTL reaper failed: {}", it.message) }
        }
    }
    scope.launch {
        while (isActive) {
            delay(config.metricsLogInterval.toMillis())
            runCatching { withContext(Dispatchers.IO) { store.metrics() } }
                .onSuccess { metrics.logSummary(log, it) }
                .onFailure { log.warn("metrics collection failed: {}", it.message) }
        }
    }

    Runtime.getRuntime().addShutdownHook(
        Thread {
            log.info("shutting down relay")
            scope.cancel()
            runCatching { server.shutdown() }
            runCatching { store.close() }
        },
    )

    server.awaitTermination()
}
