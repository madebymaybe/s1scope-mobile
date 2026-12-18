package com.s1scope.mobile.ui

import com.s1scope.mobile.data.AutoConnectDecision

/** Top-level destinations of the app. */
enum class AppScreen {
    CONNECT, TELEMETRY, HISTORY, CHARGE_HISTORY, RIDE_DETAIL, SYNCED_DETAIL, RELAY, BACKUP
}

/**
 * Where the system back button goes from [screen], or `null` when back should
 * leave the app.
 *
 * Only the home screen lets the app exit: the connection screen when
 * disconnected, the live telemetry screen while connected. Every other
 * destination is a layer on top of it and consumes back.
 *
 * [hasConfiguredSession] is the away-from-home case: a configured user whose
 * LAN session is not live (cellular, away from the scooter network) still
 * has telemetry as home, so History and Relay return there instead of to
 * the connection form. [explicitlyDisconnected] overrides both: after an
 * explicit disconnect the form is home again (the ViewModel also clears
 * [hasConfiguredSession] then, so the two agree in the app; the parameter
 * keeps the pure helper correct for any caller). The defaults preserve the
 * historic two-argument behaviour.
 */
fun backTarget(
    screen: AppScreen,
    isConnected: Boolean,
    hasConfiguredSession: Boolean = false,
    explicitlyDisconnected: Boolean = false,
): AppScreen? {
    val home = if (explicitlyDisconnected) {
        AppScreen.CONNECT
    } else if (isConnected || hasConfiguredSession) {
        AppScreen.TELEMETRY
    } else {
        AppScreen.CONNECT
    }
    return when (screen) {
        AppScreen.CONNECT, AppScreen.TELEMETRY -> null
        AppScreen.HISTORY -> home
        AppScreen.CHARGE_HISTORY -> AppScreen.HISTORY
        AppScreen.RIDE_DETAIL -> AppScreen.HISTORY
        AppScreen.SYNCED_DETAIL -> AppScreen.HISTORY
        // Backup and Connection settings both live inside Settings now.
        AppScreen.BACKUP -> AppScreen.CONNECT
        AppScreen.RELAY -> AppScreen.CONNECT
    }
}

/**
 * Back destination for the Settings/connection screen itself. For a paired
 * user Settings is opened from Home, so system Back returns Home instead of
 * exiting the app; first-run setup has no destination.
 */
fun connectionBackTarget(setupComplete: Boolean): AppScreen? =
    if (setupComplete) AppScreen.TELEMETRY else null

/**
 * First screen shown when the app opens.
 *
 * A configured user whose previous session was left enabled lands on the
 * live/home screen straight away — either because the controller is already
 * connected, optimistically while the single auto-reconnect attempt runs, or
 * (away from home) with the LAN attempt skipped on cellular while relay
 * sync catches up. Only a user with no usable prior session starts on the
 * connection form.
 */
fun initialScreen(decision: AutoConnectDecision): AppScreen = when (decision) {
    AutoConnectDecision.ALREADY_CONNECTED,
    AutoConnectDecision.ATTEMPT_RECONNECT,
    AutoConnectDecision.AWAY_FROM_SCOOTER,
    -> AppScreen.TELEMETRY
    AutoConnectDecision.SHOW_CONNECTION_FORM -> AppScreen.CONNECT
}

/**
 * Screen after the connection state changes.
 *
 * Becoming connected only promotes the connection form to telemetry (a user
 * browsing history is never yanked away). Losing the LAN connection returns
 * telemetry to the form only when there is no configured home session to
 * stay on: while an auto-reconnect attempt is in flight the optimistic
 * telemetry landing is held, and a configured user who is simply away from
 * the scooter (LAN unreachable on cellular/another network) stays on
 * telemetry showing last-known values plus the relay-sync state. An
 * explicit disconnect always returns telemetry to the form and suppresses
 * auto-connect, even if a configured session was just cleared by it.
 *
 * The two new parameters default to the historic behaviour, so existing
 * two/three-argument call sites keep their meaning.
 */
fun screenAfterConnectionChange(
    current: AppScreen,
    isConnected: Boolean,
    isAutoConnecting: Boolean,
    hasConfiguredSession: Boolean = false,
    explicitlyDisconnected: Boolean = false,
): AppScreen = when {
    isConnected -> if (current == AppScreen.CONNECT) AppScreen.TELEMETRY else current
    explicitlyDisconnected -> if (current == AppScreen.TELEMETRY) AppScreen.CONNECT else current
    isAutoConnecting -> current
    hasConfiguredSession -> current
    current == AppScreen.TELEMETRY -> AppScreen.CONNECT
    else -> current
}
