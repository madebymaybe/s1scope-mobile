package com.olaha.relay.util

import com.google.protobuf.ByteString
import java.security.MessageDigest
import java.security.SecureRandom

private val HEX = "0123456789abcdef".toCharArray()
private val RANDOM = SecureRandom()

/** Lowercase hex. Used only for identifiers and file names, never for payload logging. */
fun ByteArray.toHex(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xff
        out[i * 2] = HEX[v ushr 4]
        out[i * 2 + 1] = HEX[v and 0x0f]
    }
    return String(out)
}

fun ByteString.toHex(): String = toByteArray().toHex()

fun hexToBytes(hex: String): ByteArray {
    val clean = hex.trim()
    require(clean.length % 2 == 0) { "hex string must have an even length" }
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(clean[i * 2], 16)
        val lo = Character.digit(clean[i * 2 + 1], 16)
        require(hi >= 0 && lo >= 0) { "invalid hex string" }
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

fun sha256(vararg parts: ByteArray): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    for (part in parts) md.update(part)
    return md.digest()
}

fun sha256Hex(bytes: ByteArray): String = sha256(bytes).toHex()

fun randomBytes(count: Int): ByteArray = ByteArray(count).also { RANDOM.nextBytes(it) }
