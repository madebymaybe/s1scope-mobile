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
    /**
     * Epoch of [relayPublicKeyHex]: incremented whenever the bundled relay
     * key rotates in an app release. 0 means unset (legacy installs that
     * predate bundled provisioning); [BundledRelayKey.effective] upgrades
     * those to the bundled key/epoch on load.
     */
    val relayKeyEpoch: Int = 0,
    /**
     * The scooter's routing identity, learned from the companion-provisioning
     * response: 16-byte scooter id (32 hex chars) and its X25519 identity
     * public key (64 hex chars). Needed to decrypt end-to-end encrypted
     * batches and live frames. Empty until the phone has provisioned the
     * scooter at least once from a node that returns them.
     */
    val scooterIdHex: String = "",
    val scooterIdentityPublicKeyHex: String = "",
) {
    fun phoneIdBytes(): ByteArray? = PhoneId.fromHex(phoneIdHex)

    fun relayPublicKeyBytes(): ByteArray? =
        Hex.decode(relayPublicKeyHex.trim())?.takeIf { it.size == 32 }

    /** Pinned scooter X25519 identity public key, or null when unknown/malformed. */
    fun scooterIdentityPublicKeyBytes(): ByteArray? =
        Hex.decode(scooterIdentityPublicKeyHex.trim())?.takeIf { it.size == 32 }

    /** True when the relay fallback endpoint itself is usable. */
    fun isConfigured(): Boolean =
        enabled && host.isNotBlank() && port in 1..65535 && phoneIdBytes() != null

    companion object {
        /** Same default as `RelayConfig.DEFAULT_LISTEN_PORT`. */
        const val DEFAULT_PORT = 50051
    }
}

/**
 * The relay public key bundled with this app release, and its epoch.
 *
 * Beta key rotation is delivered by app updates only: a new release bumps
 * [EPOCH] (and [PUBLIC_KEY_HEX] when the relay key changes), and
 * [effective] then wins over any older stored pin — including a manually
 * entered one — so existing installs pick up the rotation with no user
 * action beyond updating the app. The phone pushes the effective pin to
 * the scooter over the paired LAN connection, where the same epoch gate
 * rejects rollbacks from older phones.
 *
 * A manually entered override is still honored while its stored epoch is
 * not older than the bundled one (dev/emergency use on the phone, where
 * paste works); it never needs to be typed on the scooter.
 */
object DeveloperRelay {
    const val HOST = "85743642.xyz"
    const val PORT = 443
    const val TLS = true
    val PUBLIC_KEY_HEX = BundledRelayKey.PUBLIC_KEY_HEX
    val EPOCH = BundledRelayKey.EPOCH
}

object BundledRelayKey {
    const val PUBLIC_KEY_HEX =
        "53ecf68f702042b6c0654122cd477946c1acc6fdfe76a887f70f1b4f6f5c3164"
    const val EPOCH = 1

    /**
     * Resolves the pin to use from a stored/manual [storedPinHex] at
     * [storedEpoch]: the bundled key wins whenever the stored epoch is
     * older than [EPOCH] (or the stored pin is missing/invalid); otherwise
     * a valid stored pin (manual override) is kept at its own epoch.
     */
    fun effective(storedPinHex: String, storedEpoch: Int): Pair<String, Int> {
        val stored = storedPinHex.trim().lowercase()
        val storedValid = Hex.decode(stored)?.size == 32
        return when {
            EPOCH > storedEpoch -> PUBLIC_KEY_HEX to EPOCH
            storedValid -> stored to storedEpoch
            else -> PUBLIC_KEY_HEX to EPOCH
        }
    }
}
