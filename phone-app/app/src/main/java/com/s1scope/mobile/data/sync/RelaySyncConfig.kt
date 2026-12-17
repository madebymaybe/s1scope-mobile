package com.s1scope.mobile.data.sync

/**
 * Relay endpoint and identity settings.
 *
 * Defaults are development-friendly: plaintext gRPC to the relay's default
 * loopback port, sync disabled until the owner turns it on. TLS is a transport
 * option only; it never makes the relay trusted for the authenticity of the
 * data it routes (ADR-0004).
 *
 * The relay fields describe only the remote fallback endpoint. Sync can also
 * run against the scooter's local sync server (see [SyncEndpoint]): that works
 * even while [enabled] is false, as long as a LAN host and API key are saved,
 * and [preferLocalSync] (persisted, default true) controls whether the local
 * endpoint is preferred over this relay.
 */
data class RelaySyncConfig(
    val host: String = "",
    val port: Int = DEFAULT_PORT,
    val tls: Boolean = false,
    val enabled: Boolean = false,
    val phoneIdHex: String = "",
    val preferLocalSync: Boolean = true,
    /** Pinned relay X25519 public key, as 64 hex characters (32 bytes). */
    val relayPublicKeyHex: String = "",
) {
    fun phoneIdBytes(): ByteArray? = PhoneId.fromHex(phoneIdHex)

    fun relayPublicKeyBytes(): ByteArray? =
        Hex.decode(relayPublicKeyHex.trim())?.takeIf { it.size == 32 }

    /** True when the relay fallback endpoint itself is usable. */
    fun isConfigured(): Boolean =
        enabled && host.isNotBlank() && port in 1..65535 && phoneIdBytes() != null

    companion object {
        /** Same default as `RelayConfig.DEFAULT_LISTEN_PORT`. */
        const val DEFAULT_PORT = 50051
    }
}
