package com.s1scope.mobile.data

/** What the app should do about the LAN connection when it is opened. */
enum class AutoConnectDecision {
    /** The ride-session controller/service is already connected: land on telemetry now. */
    ALREADY_CONNECTED,

    /**
     * A previous session was left enabled (saved host/port/API key and the
     * persisted recording-enabled flag): try to reconnect once, optimistically
     * landing on telemetry and returning to the form if that attempt fails.
     */
    ATTEMPT_RECONNECT,

    /** No usable prior session (nothing saved, never enabled, or explicitly disconnected). */
    SHOW_CONNECTION_FORM,
}

/**
 * Inputs for [AutoConnectRules.decide], gathered from `SettingsStore` (saved
 * connection + persisted recording-enabled flag) and the live
 * `RideSessionController` state. Kept as plain values so the decision is
 * unit-testable on the JVM without Android types.
 *
 * [explicitlyDisconnected] is the in-process belt-and-braces twin of
 * `recordingEnabled == false`: `RideSessionController.disconnect()` persists
 * the flag as disabled, and the ViewModel also remembers an explicit
 * disconnect for its own lifetime so no later code path in that process can
 * resurrect an auto-connect the user just turned off.
 */
data class AutoConnectInputs(
    val savedHost: String,
    val savedPort: Int,
    val savedApiKey: String,
    val recordingEnabled: Boolean,
    val alreadyConnected: Boolean,
    val explicitlyDisconnected: Boolean = false,
)

/**
 * Pure auto-connect / landing decision.
 *
 * Precedence: an explicit disconnect in this process always wins (it must
 * never be auto-undone); an already-live controller session lands on
 * telemetry immediately; otherwise a reconnect is attempted only when a
 * complete saved connection exists *and* the previous session was left
 * enabled. The recording-enabled flag is set when a session starts and
 * cleared by an explicit disconnect, so "saved but disabled" covers both
 * "never connected successfully" and "user disconnected" after a restart.
 */
object AutoConnectRules {

    fun decide(inputs: AutoConnectInputs): AutoConnectDecision = when {
        inputs.explicitlyDisconnected -> AutoConnectDecision.SHOW_CONNECTION_FORM
        inputs.alreadyConnected -> AutoConnectDecision.ALREADY_CONNECTED
        !inputs.recordingEnabled -> AutoConnectDecision.SHOW_CONNECTION_FORM
        !hasSavedConfig(inputs.savedHost, inputs.savedPort, inputs.savedApiKey) ->
            AutoConnectDecision.SHOW_CONNECTION_FORM
        else -> AutoConnectDecision.ATTEMPT_RECONNECT
    }

    /** True when host, port and API key are all present and valid. */
    fun hasSavedConfig(host: String, port: Int, apiKey: String): Boolean =
        ConnectionSettingsRules.validate(host, port.toString(), apiKey) is ValidationResult.Valid
}
