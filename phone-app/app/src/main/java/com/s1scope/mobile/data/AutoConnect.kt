package com.s1scope.mobile.data

import com.s1scope.mobile.data.sync.DefaultNetworkKind

/** What the app should do about the LAN connection when it is opened. */
enum class AutoConnectDecision {
    /** The ride-session controller/service is already connected: land on telemetry now. */
    ALREADY_CONNECTED,

    /**
     * A previous session was left enabled (saved host/port/API key and the
     * persisted recording-enabled flag): try to reconnect once, optimistically
     * landing on telemetry. A network (unreachable) failure while away keeps
     * the user on telemetry in the away/relay state; see AppNavigation.
     */
    ATTEMPT_RECONNECT,

    /**
     * A previous session was left enabled, but the default network is
     * cellular-only, so the saved private-LAN address cannot be reached:
     * skip the LAN HTTP attempt entirely (no waiting out its timeout) and
     * land on telemetry in the away state while relay sync runs. A live
     * discovery on the active network is the only exception.
     */
    AWAY_FROM_SCOOTER,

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
 *
 * [networkKind] is the default network at startup: on cellular-only the
 * saved LAN host is unroutable, so the decision is [AWAY_FROM_SCOOTER]
 * instead of a doomed HTTP attempt — unless [hasDiscoveredLocalHost] says a
 * live discovery on the active network found the scooter anyway.
 */
data class AutoConnectInputs(
    val savedHost: String,
    val savedPort: Int,
    val savedApiKey: String,
    val recordingEnabled: Boolean,
    val alreadyConnected: Boolean,
    val explicitlyDisconnected: Boolean = false,
    val networkKind: DefaultNetworkKind = DefaultNetworkKind.UNKNOWN,
    val hasDiscoveredLocalHost: Boolean = false,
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
 * A complete, enabled prior session on a cellular-only network is
 * [AutoConnectDecision.AWAY_FROM_SCOOTER]: home-but-away, with no LAN
 * attempt.
 */
object AutoConnectRules {

    fun decide(inputs: AutoConnectInputs): AutoConnectDecision = when {
        inputs.explicitlyDisconnected -> AutoConnectDecision.SHOW_CONNECTION_FORM
        inputs.alreadyConnected -> AutoConnectDecision.ALREADY_CONNECTED
        !inputs.recordingEnabled -> AutoConnectDecision.SHOW_CONNECTION_FORM
        !hasSavedConfig(inputs.savedHost, inputs.savedPort, inputs.savedApiKey) ->
            AutoConnectDecision.SHOW_CONNECTION_FORM
        inputs.networkKind.isCellularOnly() && !inputs.hasDiscoveredLocalHost ->
            AutoConnectDecision.AWAY_FROM_SCOOTER
        else -> AutoConnectDecision.ATTEMPT_RECONNECT
    }

    /** True only for the decision that actually dials the saved LAN host over HTTP. */
    fun shouldAttemptLanReconnect(inputs: AutoConnectInputs): Boolean =
        decide(inputs) == AutoConnectDecision.ATTEMPT_RECONNECT

    /**
     * True when a LAN attempt must be skipped because the user is away on a
     * cellular-only network (a prior session exists, but there is nothing to
     * dial). Mirrors the [AutoConnectDecision.AWAY_FROM_SCOOTER] branch.
     */
    fun isAwayOnCellular(inputs: AutoConnectInputs): Boolean =
        decide(inputs) == AutoConnectDecision.AWAY_FROM_SCOOTER

    /** True when host, port and API key are all present and valid. */
    fun hasSavedConfig(host: String, port: Int, apiKey: String): Boolean =
        ConnectionSettingsRules.validate(host, port.toString(), apiKey) is ValidationResult.Valid
}
