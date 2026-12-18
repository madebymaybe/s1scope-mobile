package com.s1scope.mobile.ui

import com.s1scope.mobile.data.AutoConnectDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AppNavigationTest {

    @Test
    fun `back leaves the app only from the home screen`() {
        assertNull(backTarget(AppScreen.CONNECT, isConnected = false))
        assertNull(backTarget(AppScreen.TELEMETRY, isConnected = true))
    }

    @Test
    fun `history returns to the connection screen when disconnected`() {
        assertEquals(AppScreen.CONNECT, backTarget(AppScreen.HISTORY, isConnected = false))
    }

    @Test
    fun `history returns to the live screen when connected`() {
        assertEquals(AppScreen.TELEMETRY, backTarget(AppScreen.HISTORY, isConnected = true))
    }

    @Test
    fun `ride detail returns to history`() {
        assertEquals(AppScreen.HISTORY, backTarget(AppScreen.RIDE_DETAIL, isConnected = false))
        assertEquals(AppScreen.HISTORY, backTarget(AppScreen.RIDE_DETAIL, isConnected = true))
    }

    @Test
    fun `synced detail returns to history`() {
        assertEquals(AppScreen.HISTORY, backTarget(AppScreen.SYNCED_DETAIL, isConnected = false))
        assertEquals(AppScreen.HISTORY, backTarget(AppScreen.SYNCED_DETAIL, isConnected = true))
    }

    @Test
    fun `relay settings return to the connection screen`() {
        assertEquals(AppScreen.CONNECT, backTarget(AppScreen.RELAY, isConnected = false))
    }

    @Test
    fun `already connected lands on telemetry immediately`() {
        assertEquals(
            AppScreen.TELEMETRY,
            initialScreen(AutoConnectDecision.ALREADY_CONNECTED),
        )
    }

    @Test
    fun `a prior enabled session lands on telemetry for the auto-reconnect`() {
        assertEquals(
            AppScreen.TELEMETRY,
            initialScreen(AutoConnectDecision.ATTEMPT_RECONNECT),
        )
    }

    @Test
    fun `no prior session starts on the connection form`() {
        assertEquals(
            AppScreen.CONNECT,
            initialScreen(AutoConnectDecision.SHOW_CONNECTION_FORM),
        )
    }

    @Test
    fun `becoming connected promotes only the connection form`() {
        assertEquals(
            AppScreen.TELEMETRY,
            screenAfterConnectionChange(AppScreen.CONNECT, isConnected = true, isAutoConnecting = false),
        )
        assertEquals(
            AppScreen.HISTORY,
            screenAfterConnectionChange(AppScreen.HISTORY, isConnected = true, isAutoConnecting = false),
        )
        assertEquals(
            AppScreen.TELEMETRY,
            screenAfterConnectionChange(AppScreen.TELEMETRY, isConnected = true, isAutoConnecting = false),
        )
    }

    @Test
    fun `an in-flight auto-reconnect holds the telemetry landing`() {
        assertEquals(
            AppScreen.TELEMETRY,
            screenAfterConnectionChange(AppScreen.TELEMETRY, isConnected = false, isAutoConnecting = true),
        )
    }

    @Test
    fun `a finished attempt without a connection returns to the form`() {
        // No configured session (historic two/three-argument call): a failed
        // attempt, or an explicit disconnect, lands back on the form.
        assertEquals(
            AppScreen.CONNECT,
            screenAfterConnectionChange(AppScreen.TELEMETRY, isConnected = false, isAutoConnecting = false),
        )
    }

    @Test
    fun `away from home with a configured session stays on telemetry`() {
        // Cellular startup: the LAN attempt is skipped or fails unreachable,
        // the user is configured, and home must not bounce to the form.
        assertEquals(
            AppScreen.TELEMETRY,
            screenAfterConnectionChange(
                AppScreen.TELEMETRY,
                isConnected = false,
                isAutoConnecting = false,
                hasConfiguredSession = true,
            ),
        )
        assertEquals(
            AppScreen.TELEMETRY,
            screenAfterConnectionChange(
                AppScreen.TELEMETRY,
                isConnected = false,
                isAutoConnecting = false,
                hasConfiguredSession = true,
                explicitlyDisconnected = false,
            ),
        )
    }

    @Test
    fun `explicit disconnect returns to the form even with a configured session`() {
        assertEquals(
            AppScreen.CONNECT,
            screenAfterConnectionChange(
                AppScreen.TELEMETRY,
                isConnected = false,
                isAutoConnecting = false,
                hasConfiguredSession = true,
                explicitlyDisconnected = true,
            ),
        )
    }

    @Test
    fun `no configured session still returns to the form when disconnected`() {
        assertEquals(
            AppScreen.CONNECT,
            screenAfterConnectionChange(
                AppScreen.TELEMETRY,
                isConnected = false,
                isAutoConnecting = false,
                hasConfiguredSession = false,
            ),
        )
    }

    @Test
    fun `away user lands on telemetry at startup`() {
        assertEquals(
            AppScreen.TELEMETRY,
            initialScreen(AutoConnectDecision.AWAY_FROM_SCOOTER),
        )
    }

    @Test
    fun `history returns to telemetry for a configured away user and connection settings returns to settings`() {
        assertEquals(
            AppScreen.TELEMETRY,
            backTarget(AppScreen.HISTORY, isConnected = false, hasConfiguredSession = true),
        )
        assertEquals(
            AppScreen.CONNECT,
            backTarget(AppScreen.RELAY, isConnected = false, hasConfiguredSession = true),
        )
    }

    @Test
    fun `history and connection settings return to the form after an explicit disconnect`() {
        assertEquals(
            AppScreen.CONNECT,
            backTarget(
                AppScreen.HISTORY,
                isConnected = false,
                hasConfiguredSession = true,
                explicitlyDisconnected = true,
            ),
        )
        assertEquals(
            AppScreen.CONNECT,
            backTarget(
                AppScreen.RELAY,
                isConnected = false,
                hasConfiguredSession = true,
                explicitlyDisconnected = true,
            ),
        )
    }

    @Test
    fun `history and connection settings return to the form without a configured session`() {
        assertEquals(
            AppScreen.CONNECT,
            backTarget(AppScreen.HISTORY, isConnected = false, hasConfiguredSession = false),
        )
        assertEquals(
            AppScreen.CONNECT,
            backTarget(AppScreen.RELAY, isConnected = false, hasConfiguredSession = false),
        )
        assertEquals(
            AppScreen.CONNECT,
            backTarget(AppScreen.RELAY, isConnected = true, hasConfiguredSession = false),
        )
    }

    @Test
    fun `settings back returns home for a paired user and is disabled during first-run setup`() {
        assertEquals(AppScreen.TELEMETRY, connectionBackTarget(setupComplete = true))
        assertNull(connectionBackTarget(setupComplete = false))
    }

    @Test
    fun `backup returns to settings`() {
        assertEquals(AppScreen.CONNECT, backTarget(AppScreen.BACKUP, isConnected = true))
        assertEquals(AppScreen.CONNECT, backTarget(AppScreen.BACKUP, isConnected = false))
    }

    @Test
    fun `losing the connection leaves other screens alone`() {
        assertEquals(
            AppScreen.CONNECT,
            screenAfterConnectionChange(AppScreen.CONNECT, isConnected = false, isAutoConnecting = false),
        )
        assertEquals(
            AppScreen.HISTORY,
            screenAfterConnectionChange(AppScreen.HISTORY, isConnected = false, isAutoConnecting = false),
        )
    }

    @Test
    fun `every screen above home consumes back`() {
        val nonHome = AppScreen.entries - setOf(AppScreen.CONNECT, AppScreen.TELEMETRY)
        nonHome.forEach { screen ->
            assertNotNull(
                "back should be consumed on $screen",
                backTarget(screen, isConnected = true),
            )
        }
    }
}
