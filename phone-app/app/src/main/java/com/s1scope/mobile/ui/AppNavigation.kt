package com.s1scope.mobile.ui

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
