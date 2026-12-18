package com.s1scope.mobile.data

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** Pairing details encoded in the S1Scope Node QR code. */
data class PairingQrData(
    val host: String,
    val port: Int,
    val code: String,
)

/**
 * Parser for the node's pairing QR payload:
 * `ola-scooter://pair?v=1&host=192.168.29.93&port=8765&code=123456`.
 *
 * Pure JVM so it can be unit-tested without Android's Uri stub.
 */
object PairingQr {
    private val CODE_PATTERN = Regex("^\\d{6}$")

    fun parse(raw: String): PairingQrData? {
        val uri = try {
            URI(raw.trim())
        } catch (_: Exception) {
            return null
        }
        if (!uri.scheme.equals("ola-scooter", ignoreCase = true)) return null
        val authority = uri.host ?: uri.authority
        if (!authority.equals("pair", ignoreCase = true)) return null
        if (!uri.path.isNullOrEmpty()) return null
        val params = parseQuery(uri.rawQuery) ?: return null
        if (params["v"] != "1") return null
        val host = params["host"]
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it.none(Char::isWhitespace) && !it.contains("://") }
            ?: return null
        val port = params["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val code = params["code"]?.takeIf { CODE_PATTERN.matches(it) } ?: return null
        return PairingQrData(host = host, port = port, code = code)
    }

    private fun parseQuery(rawQuery: String?): Map<String, String>? {
        if (rawQuery.isNullOrEmpty()) return null
        val out = LinkedHashMap<String, String>()
        for (part in rawQuery.split('&')) {
            if (part.isEmpty()) continue
            val index = part.indexOf('=')
            val key = if (index >= 0) part.substring(0, index) else part
            val value = if (index >= 0) part.substring(index + 1) else ""
            out[decode(key)] = decode(value)
        }
        return out
    }

    private fun decode(value: String): String =
        try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            value
        }
}
