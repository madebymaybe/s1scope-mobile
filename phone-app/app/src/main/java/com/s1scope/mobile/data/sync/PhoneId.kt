package com.s1scope.mobile.data.sync

import java.security.SecureRandom

/**
 * Stable phone identity used for relay routing.
 *
 * The id is 16 random bytes generated once and persisted. It is only a routing
 * handle: it is not a key and proves nothing about the phone (the real identity
 * key is part of the pending security review).
 */
object PhoneId {
    const val LENGTH = 16

    fun newRandomHex(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(LENGTH)
        random.nextBytes(bytes)
        return Hex.encode(bytes)
    }

    /** Parses a persisted id, returning null unless it is exactly [LENGTH] bytes. */
    fun fromHex(hex: String): ByteArray? =
        Hex.decode(hex)?.takeIf { it.size == LENGTH }
}
