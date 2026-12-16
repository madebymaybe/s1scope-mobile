package com.s1scope.mobile.data.ble

import com.s1scope.mobile.data.sync.Hex
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure cryptographic primitives for the phone side of the BLE unlock protocol.
 *
 * These constructions must match the scooter side exactly
 * (see `ola-ha-companion/docs/BLE_UNLOCK_PROTOCOL.md` and
 * `com.olaha.service.ble.BleAuth` there):
 *
 * - Connection proof: `HMAC-SHA256(secret, ASCII "unlock-v1" || nonce)`
 * - Proximity token: first 12 bytes of
 *   `HMAC-SHA256(secret, ASCII "prox-v1" || counter as unsigned 64-bit BE)`
 *
 * Pure JVM (no Android types) so the known-answer vectors shared with the
 * scooter implementation can be pinned in unit tests. The shared secret is
 * never transmitted; only HMAC outputs cross the link.
 */
object BleUnlockAuth {
    const val SECRET_BYTES = 32
    const val SECRET_HEX_LENGTH = SECRET_BYTES * 2
    const val NONCE_BYTES = 32
    const val PROOF_BYTES = 32
    const val TOKEN_BYTES = 12
    const val COUNTER_BYTES = 8

    /** Domain-separation prefixes, as ASCII, per the protocol document. */
    val CONNECTION_DOMAIN: ByteArray = "unlock-v1".toByteArray(Charsets.US_ASCII)
    val LOCK_DOMAIN: ByteArray = "lock-v1".toByteArray(Charsets.US_ASCII)
    val PROXIMITY_DOMAIN: ByteArray = "prox-v1".toByteArray(Charsets.US_ASCII)

    /**
     * Parses a 32-byte secret from hex: trims surrounding whitespace, accepts
     * upper- or lower-case, and requires exactly 64 hex characters.
     * Returns null for anything else instead of throwing, so callers can show
     * a validation message rather than crash.
     */
    fun parseSecretHex(raw: String): ByteArray? {
        val hex = raw.trim().lowercase()
        if (hex.length != SECRET_HEX_LENGTH) return null
        val bytes = Hex.decode(hex) ?: return null
        return bytes.takeIf { it.size == SECRET_BYTES }
    }

    /** Formats [secret] as 64 lowercase hex characters. Requires 32 bytes. */
    fun formatSecretHex(secret: ByteArray): String {
        require(secret.size == SECRET_BYTES) { "secret must be $SECRET_BYTES bytes" }
        return Hex.encode(secret)
    }

    /** `HMAC-SHA256(secret, "unlock-v1" || nonce)` — 32-byte connection proof. */
    fun unlockProof(secret: ByteArray, nonce: ByteArray): ByteArray {
        require(secret.size == SECRET_BYTES) { "secret must be $SECRET_BYTES bytes" }
        require(nonce.size == NONCE_BYTES) { "nonce must be $NONCE_BYTES bytes" }
        return hmacSha256(secret, CONNECTION_DOMAIN + nonce)
    }

    /**
     * `HMAC-SHA256(secret, "lock-v1" || nonce)` — 32-byte lock proof.
     * Domain-separated from [unlockProof], so one can never authorize the
     * other.
     */
    fun lockProof(secret: ByteArray, nonce: ByteArray): ByteArray {
        require(secret.size == SECRET_BYTES) { "secret must be $SECRET_BYTES bytes" }
        require(nonce.size == NONCE_BYTES) { "nonce must be $NONCE_BYTES bytes" }
        return hmacSha256(secret, LOCK_DOMAIN + nonce)
    }

    /** `counter` as 8-byte big-endian (unsigned contents; negative rejected). */
    fun counterBytes(counter: Long): ByteArray {
        require(counter >= 0L) { "counter must not be negative" }
        return ByteBuffer.allocate(COUNTER_BYTES).putLong(counter).array()
    }

    /** First 12 bytes of `HMAC-SHA256(secret, "prox-v1" || counter BE64)`. */
    fun proximityToken(secret: ByteArray, counter: Long): ByteArray {
        require(secret.size == SECRET_BYTES) { "secret must be $SECRET_BYTES bytes" }
        return hmacSha256(secret, PROXIMITY_DOMAIN + counterBytes(counter))
            .copyOf(TOKEN_BYTES)
    }

    /**
     * The 20-byte proximity service data advertised by the phone:
     * `counter[8] (BE) || token[12]`, exactly as the scooter parser expects.
     */
    fun proximityServiceData(secret: ByteArray, counter: Long): ByteArray =
        ByteBuffer.allocate(COUNTER_BYTES + TOKEN_BYTES)
            .putLong(counter)
            .put(proximityToken(secret, counter))
            .array()

    private fun hmacSha256(secret: ByteArray, message: ByteArray): ByteArray {
        require(secret.isNotEmpty()) { "secret must not be empty" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(message)
    }
}

/**
 * Pure rules for the persisted proximity counter.
 *
 * The counter must be strictly increasing for the phone's lifetime: the
 * scooter accepts only `counter > lastAcceptedCounter` and persists the
 * accepted value, so reusing a counter (or regressing after a reset) makes
 * every later advertisement look stale/replayed until the counter passes
 * the scooter's stored value again. Gaps are fine.
 */
object ProximityCounterRules {
    /** The counter after [current]: [current] + 1. Rejects negative/overflow. */
    fun next(current: Long): Long {
        require(current >= 0L) { "counter must not be negative" }
        require(current != Long.MAX_VALUE) { "proximity counter overflow" }
        return current + 1L
    }
}

/**
 * Increment-and-persist counter over caller-supplied load/save functions.
 *
 * Extracted from the SharedPreferences-backed store so the
 * monotonic-across-instances behaviour (the part that matters for replay
 * protection) is testable on the JVM with a fake backing value: two
 * instances sharing one backing store must never hand out the same value.
 */
class MonotonicProximityCounter(
    private val load: () -> Long,
    private val save: (Long) -> Unit,
) {
    @Synchronized
    fun current(): Long = load().coerceAtLeast(0L)

    /**
     * Advances the persisted counter by one and returns the new value.
     * The value is persisted *before* it is returned (and therefore before
     * any advertisement using it), so a crash cannot reuse it.
     */
    @Synchronized
    fun incrementAndPersist(): Long {
        val next = ProximityCounterRules.next(current())
        save(next)
        return next
    }
}
