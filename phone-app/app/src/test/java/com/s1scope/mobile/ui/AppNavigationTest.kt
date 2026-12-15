package com.s1scope.mobile.ui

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
