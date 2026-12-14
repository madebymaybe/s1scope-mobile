package com.olaha.relay.config

import com.olaha.relay.util.hexToBytes
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration

/**
 * Relay configuration. Defaults are safe for local development: the relay binds
 * to loopback, uses plaintext gRPC only when no TLS certificate is configured,
 * keeps ciphertext for 72 hours and allows 128 MiB per scooter.
 */
data class RelayConfig(
    val listenHost: String = DEFAULT_LISTEN_HOST,
    val listenPort: Int = DEFAULT_LISTEN_PORT,
    val dataDir: Path = Paths.get("relay-data"),
    val tlsCertPath: Path? = null,
    val tlsKeyPath: Path? = null,
    val ttl: Duration = Duration.ofHours(72),
    val perScooterQuotaBytes: Long = 128L * 1024 * 1024,
    val globalCapBytes: Long = 10L * 1024 * 1024 * 1024,
    val maxBatchBytes: Int = 1024 * 1024,
    val maxMessageBytes: Int = 4 * 1024 * 1024,
    val authDeadline: Duration = Duration.ofSeconds(30),
    val reaperInterval: Duration = Duration.ofSeconds(60),
    val metricsLogInterval: Duration = Duration.ofMinutes(5),
    val relayId: ByteArray = ByteArray(0),
    val requireAuthentication: Boolean = true,
) {
    init {
        require(listenPort in 0..65535) { "listen_port must be in 0..65535" }
        require(!ttl.isZero && !ttl.isNegative) { "ttl must be positive" }
        require(perScooterQuotaBytes > 0) { "per_scooter_quota_mib must be positive" }
        require(globalCapBytes > 0) { "global_cap_mib must be positive" }
        require(maxBatchBytes > 0) { "max_batch_bytes must be positive" }
        require(maxMessageBytes >= maxBatchBytes) { "max_message_bytes must be >= max_batch_bytes" }
        require(!authDeadline.isZero && !authDeadline.isNegative) { "auth_deadline must be positive" }
        require(!reaperInterval.isZero && !reaperInterval.isNegative) { "reaper_interval must be positive" }
        require((tlsCertPath == null) == (tlsKeyPath == null)) {
            "tls_cert and tls_key must be configured together"
        }
    }

    val tlsEnabled: Boolean get() = tlsCertPath != null && tlsKeyPath != null

    fun validateFiles() {
        if (tlsEnabled) {
            require(Files.isRegularFile(tlsCertPath)) { "TLS certificate not found: $tlsCertPath" }
            require(Files.isRegularFile(tlsKeyPath)) { "TLS key not found: $tlsKeyPath" }
        }
    }

    companion object {
        const val DEFAULT_LISTEN_HOST = "127.0.0.1"
        const val DEFAULT_LISTEN_PORT = 50051

        private val ENV_KEYS = mapOf(
            "OLA_RELAY_LISTEN_HOST" to "listen_host",
            "OLA_RELAY_LISTEN_PORT" to "listen_port",
            "OLA_RELAY_DATA_DIR" to "data_dir",
            "OLA_RELAY_TLS_CERT" to "tls_cert",
            "OLA_RELAY_TLS_KEY" to "tls_key",
            "OLA_RELAY_TTL_SECONDS" to "ttl_seconds",
            "OLA_RELAY_PER_SCOOTER_QUOTA_MIB" to "per_scooter_quota_mib",
            "OLA_RELAY_GLOBAL_CAP_MIB" to "global_cap_mib",
            "OLA_RELAY_MAX_BATCH_BYTES" to "max_batch_bytes",
            "OLA_RELAY_MAX_MESSAGE_BYTES" to "max_message_bytes",
            "OLA_RELAY_AUTH_DEADLINE_SECONDS" to "auth_deadline_seconds",
            "OLA_RELAY_REAPER_INTERVAL_SECONDS" to "reaper_interval_seconds",
            "OLA_RELAY_METRICS_LOG_INTERVAL_SECONDS" to "metrics_log_interval_seconds",
            "OLA_RELAY_RELAY_ID_HEX" to "relay_id_hex",
            "OLA_RELAY_REQUIRE_AUTHENTICATION" to "require_authentication",
        )

        /**
         * Loads configuration from [path] when it exists, otherwise uses defaults,
         * then applies `OLA_RELAY_*` environment overrides.
         */
        fun load(path: Path? = null, env: Map<String, String> = System.getenv()): RelayConfig {
            val text = if (path != null && Files.isRegularFile(path)) Files.readString(path) else ""
            return parse(text, env)
        }

        fun parse(text: String, env: Map<String, String> = emptyMap()): RelayConfig {
            val values = LinkedHashMap<String, String>()
            text.lineSequence().forEachIndexed { index, raw ->
                val line = raw.substringBefore('#').trim()
                if (line.isEmpty()) return@forEachIndexed
                val eq = line.indexOf('=')
                require(eq > 0) { "invalid config line ${index + 1}: $raw" }
                values[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
            for ((envName, key) in ENV_KEYS) {
                env[envName]?.takeIf { it.isNotBlank() }?.let { values[key] = it }
            }

            fun str(key: String, default: String): String = values[key] ?: default
            fun long(key: String, default: Long): Long =
                values[key]?.let { it.toLongOrNull() ?: error("$key must be an integer") } ?: default
            fun int(key: String, default: Int): Int =
                values[key]?.let { it.toIntOrNull() ?: error("$key must be an integer") } ?: default
            fun bool(key: String, default: Boolean): Boolean =
                values[key]?.let { it.toBooleanStrictOrNull() ?: error("$key must be true or false") } ?: default
            fun path(key: String): Path? = values[key]?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }

            return RelayConfig(
                listenHost = str("listen_host", DEFAULT_LISTEN_HOST),
                listenPort = int("listen_port", DEFAULT_LISTEN_PORT),
                dataDir = path("data_dir") ?: Paths.get("relay-data"),
                tlsCertPath = path("tls_cert"),
                tlsKeyPath = path("tls_key"),
                ttl = Duration.ofSeconds(long("ttl_seconds", Duration.ofHours(72).seconds)),
                perScooterQuotaBytes = mibToBytes(long("per_scooter_quota_mib", 128)),
                globalCapBytes = mibToBytes(long("global_cap_mib", 10 * 1024)),
                maxBatchBytes = int("max_batch_bytes", 1024 * 1024),
                maxMessageBytes = int("max_message_bytes", 4 * 1024 * 1024),
                authDeadline = Duration.ofSeconds(long("auth_deadline_seconds", 30)),
                reaperInterval = Duration.ofSeconds(long("reaper_interval_seconds", 60)),
                metricsLogInterval = Duration.ofSeconds(long("metrics_log_interval_seconds", 300)),
                relayId = values["relay_id_hex"]?.let(::hexToBytes) ?: ByteArray(0),
                requireAuthentication = bool("require_authentication", true),
            )
        }

        private fun mibToBytes(mib: Long): Long = mib * 1024L * 1024L
    }
}
