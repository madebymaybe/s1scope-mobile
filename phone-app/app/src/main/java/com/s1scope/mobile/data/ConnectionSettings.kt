package com.s1scope.mobile.data

/** Connection settings persisted on the phone. */
data class ConnectionSettings(
    val host: String = "",
    val port: Int = ConnectionSettingsRules.DEFAULT_PORT,
    val apiKey: String = "",
)

sealed interface ValidationResult {
    data object Valid : ValidationResult
    data class Invalid(val message: String) : ValidationResult
}

/**
 * Pure validation/normalisation helpers shared by the UI and the ViewModel.
 * Kept free of Android types so it can be unit tested on the JVM.
 */
object ConnectionSettingsRules {
    const val DEFAULT_PORT = 8765

    private val PAIRING_CODE = Regex("^\\d{6}$")

    /** Trims input and removes a pasted `http(s)://` scheme and path. */
    fun normalizeHost(raw: String): String {
        var host = raw.trim()
        if (host.startsWith("http://", ignoreCase = true)) host = host.substring(7)
        if (host.startsWith("https://", ignoreCase = true)) host = host.substring(8)
        host = host.substringBefore('/')
        return host.trim()
    }

    fun parsePort(raw: String): Int? =
        raw.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    fun normalizeApiKey(raw: String): String = raw.trim()

    fun isValidPairingCode(raw: String): Boolean = PAIRING_CODE.matches(raw.trim())

    fun validate(host: String, port: String, apiKey: String): ValidationResult {
        validateHostAndPort(host, port)?.let { return it }
        if (normalizeApiKey(apiKey).isEmpty()) {
            return ValidationResult.Invalid("API key is required, or pair with a 6-digit code.")
        }
        return ValidationResult.Valid
    }

    fun validatePairing(host: String, port: String, pairingCode: String): ValidationResult {
        validateHostAndPort(host, port)?.let { return it }
        if (!isValidPairingCode(pairingCode)) {
            return ValidationResult.Invalid("Pairing code must be exactly 6 digits.")
        }
        return ValidationResult.Valid
    }

    private fun validateHostAndPort(host: String, port: String): ValidationResult.Invalid? {
        val normalized = normalizeHost(host)
        return when {
            normalized.isEmpty() ->
                ValidationResult.Invalid("Scooter host is required.")
            normalized.any { it.isWhitespace() } ->
                ValidationResult.Invalid("Host must not contain spaces.")
            normalized.contains(':') ->
                ValidationResult.Invalid("Enter the host without a port; use the port field.")
            parsePort(port) == null ->
                ValidationResult.Invalid("Port must be a number between 1 and 65535.")
            else -> null
        }
    }
}
