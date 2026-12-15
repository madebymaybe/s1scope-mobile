package com.s1scope.mobile.ui

import com.s1scope.mobile.data.AutoConnectDecision

/** Top-level destinations of the app. */
enum class AppScreen { CONNECT, TELEMETRY, HISTORY, RIDE_DETAIL, SYNCED_DETAIL, RELAY }

/**
 * Where the system back button goes from [screen], or `null` when back should
 * leave the app.
 *
 * Only the home screen lets the app exit: the connection screen when
 * disconnected, the live telemetry screen while connected. Every other
 * destination is a layer on top of it and consumes back.
 */
fun backTarget(screen: AppScreen, isConnected: Boolean): AppScreen? = when (screen) {
    AppScreen.CONNECT, AppScreen.TELEMETRY -> null
    AppScreen.HISTORY -> if (isConnected) AppScreen.TELEMETRY else AppScreen.CONNECT
    AppScreen.RIDE_DETAIL -> AppScreen.HISTORY
    AppScreen.SYNCED_DETAIL -> AppScreen.HISTORY
    AppScreen.RELAY -> AppScreen.CONNECT
}

/**
 * First screen shown when the app opens.
 *
 * A configured user whose previous session was left enabled lands on the
 * live/home screen straight away — either because the controller is already
 * connected, or optimistically while the single auto-reconnect attempt runs.
 * Only a user with no usable prior session starts on the connection form.
 */
fun initialScreen(decision: AutoConnectDecision): AppScreen = when (decision) {
    AutoConnectDecision.ALREADY_CONNECTED,
    AutoConnectDecision.ATTEMPT_RECONNECT,
    -> AppScreen.TELEMETRY
    AutoConnectDecision.SHOW_CONNECTION_FORM -> AppScreen.CONNECT
}

/**
 * Screen after the connection state changes.
 *
 * Becoming connected only promotes the connection form to telemetry (a user
 * browsing history is never yanked away). Losing the connection returns
 * telemetry to the form — except while an auto-reconnect attempt is still in
 * flight, which holds the optimistic telemetry landing until the attempt
 * succeeds or fails terminally.
 */
fun screenAfterConnectionChange(
    current: AppScreen,
    isConnected: Boolean,
    isAutoConnecting: Boolean,
): AppScreen = when {
    isConnected -> if (current == AppScreen.CONNECT) AppScreen.TELEMETRY else current
    isAutoConnecting -> current
    current == AppScreen.TELEMETRY -> AppScreen.CONNECT
    else -> current
}
