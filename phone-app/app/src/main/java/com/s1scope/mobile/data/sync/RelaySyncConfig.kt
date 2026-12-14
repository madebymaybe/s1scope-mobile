package com.s1scope.mobile.data.sync

/**
 * Relay endpoint and identity settings.
 *
 * Defaults are development-friendly: plaintext gRPC to the relay's default
 * loopback port, sync disabled until the owner turns it on. TLS is a transport
 * option only; it never makes the relay trusted for the authenticity of the
 * data it routes (ADR-0004).
 */
data class RelaySyncConfig(
    val host: String = "",
    val port: Int = DEFAULT_PORT,
    val tls: Boolean = false,
    val enabled: Boolean = false,
    val phoneIdHex: String = "",
) {
    fun phoneIdBytes(): ByteArray? = PhoneId.fromHex(phoneIdHex)

    fun isConfigured(): Boolean =
        enabled && host.isNotBlank() && port in 1..65535 && phoneIdBytes() != null

    companion object {
        /** Same default as `RelayConfig.DEFAULT_LISTEN_PORT`. */
        const val DEFAULT_PORT = 50051
    }
}
