package com.s1scope.mobile.data

import com.s1scope.mobile.data.sync.DefaultNetworkKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoConnectRulesTest {

    private fun inputs(
        savedHost: String = "192.168.1.42",
        savedPort: Int = 8765,
        savedApiKey: String = "secret-key",
        recordingEnabled: Boolean = true,
        alreadyConnected: Boolean = false,
        explicitlyDisconnected: Boolean = false,
        networkKind: DefaultNetworkKind = DefaultNetworkKind.UNKNOWN,
        hasDiscoveredLocalHost: Boolean = false,
    ) = AutoConnectInputs(
        savedHost = savedHost,
        savedPort = savedPort,
        savedApiKey = savedApiKey,
        recordingEnabled = recordingEnabled,
        alreadyConnected = alreadyConnected,
        explicitlyDisconnected = explicitlyDisconnected,
        networkKind = networkKind,
        hasDiscoveredLocalHost = hasDiscoveredLocalHost,
    )

    @Test
    fun `prior active session attempts a reconnect`() {
        assertEquals(
            AutoConnectDecision.ATTEMPT_RECONNECT,
            AutoConnectRules.decide(inputs()),
        )
    }

    @Test
    fun `explicit disconnect in this process is never auto-undone`() {
        // Even if every persisted signal still looks enabled, an explicit
        // disconnect this session wins.
        assertEquals(
            AutoConnectDecision.SHOW_CONNECTION_FORM,
            AutoConnectRules.decide(inputs(explicitlyDisconnected = true)),
        )
    }

    @Test
    fun `explicit disconnect persisted as recording disabled shows the form`() {
        // RideSessionController.disconnect() clears the persisted
        // recording-enabled flag, which is what a cold start reads.
        assertEquals(
            AutoConnectDecision.SHOW_CONNECTION_FORM,
            AutoConnectRules.decide(inputs(recordingEnabled = false)),
        )
    }

    @Test
    fun `no saved config shows the form even when recording was enabled`() {
        listOf(
            inputs(savedHost = ""),
            inputs(savedHost = "   "),
            inputs(savedHost = "192.168.1.42:8765"),
            inputs(savedPort = 0),
            inputs(savedPort = 70000),
            inputs(savedApiKey = ""),
            inputs(savedApiKey = "   "),
        ).forEach { input ->
            assertEquals(
                "input=$input",
                AutoConnectDecision.SHOW_CONNECTION_FORM,
                AutoConnectRules.decide(input),
            )
        }
    }

    @Test
    fun `already connected lands on telemetry without a new attempt`() {
        assertEquals(
            AutoConnectDecision.ALREADY_CONNECTED,
            AutoConnectRules.decide(inputs(alreadyConnected = true)),
        )
    }

    @Test
    fun `already connected does not need a saved config or the enabled flag`() {
        // The controller holds its session in memory (started from the
        // service); reconnecting is neither needed nor attempted.
        assertEquals(
            AutoConnectDecision.ALREADY_CONNECTED,
            AutoConnectRules.decide(
                inputs(
                    savedHost = "",
                    savedApiKey = "",
                    recordingEnabled = false,
                    alreadyConnected = true,
                ),
            ),
        )
    }

    // --- away from home (cellular) -------------------------------------------

    @Test
    fun `cellular-only skips the LAN attempt and reports away`() {
        val away = inputs(networkKind = DefaultNetworkKind.CELLULAR)

        assertEquals(AutoConnectDecision.AWAY_FROM_SCOOTER, AutoConnectRules.decide(away))
        assertFalse(
            "the saved private LAN host must not be dialled over cellular",
            AutoConnectRules.shouldAttemptLanReconnect(away),
        )
        assertTrue(AutoConnectRules.isAwayOnCellular(away))
    }

    @Test
    fun `cellular with a live discovery still attempts the reconnect`() {
        val hotspot = inputs(
            networkKind = DefaultNetworkKind.CELLULAR,
            hasDiscoveredLocalHost = true,
        )

        assertEquals(AutoConnectDecision.ATTEMPT_RECONNECT, AutoConnectRules.decide(hotspot))
        assertTrue(AutoConnectRules.shouldAttemptLanReconnect(hotspot))
    }

    @Test
    fun `wifi ethernet vpn and unknown attempt the reconnect as before`() {
        listOf(
            DefaultNetworkKind.WIFI,
            DefaultNetworkKind.ETHERNET,
            DefaultNetworkKind.VPN,
            DefaultNetworkKind.NONE,
            DefaultNetworkKind.UNKNOWN,
        ).forEach { kind ->
            assertEquals(
                "kind=$kind",
                AutoConnectDecision.ATTEMPT_RECONNECT,
                AutoConnectRules.decide(inputs(networkKind = kind)),
            )
        }
    }

    @Test
    fun `cellular does not resurrect a missing or disabled prior session`() {
        assertEquals(
            AutoConnectDecision.SHOW_CONNECTION_FORM,
            AutoConnectRules.decide(
                inputs(networkKind = DefaultNetworkKind.CELLULAR, savedHost = ""),
            ),
        )
        assertEquals(
            AutoConnectDecision.SHOW_CONNECTION_FORM,
            AutoConnectRules.decide(
                inputs(networkKind = DefaultNetworkKind.CELLULAR, recordingEnabled = false),
            ),
        )
        assertEquals(
            AutoConnectDecision.SHOW_CONNECTION_FORM,
            AutoConnectRules.decide(
                inputs(networkKind = DefaultNetworkKind.CELLULAR, explicitlyDisconnected = true),
            ),
        )
    }

    @Test
    fun `already connected on cellular still lands on telemetry`() {
        assertEquals(
            AutoConnectDecision.ALREADY_CONNECTED,
            AutoConnectRules.decide(
                inputs(networkKind = DefaultNetworkKind.CELLULAR, alreadyConnected = true),
            ),
        )
    }

    @Test
    fun `hasSavedConfig requires a valid host port and key`() {
        assertTrue(AutoConnectRules.hasSavedConfig("192.168.1.42", 8765, "secret-key"))
        assertTrue(AutoConnectRules.hasSavedConfig(" scooter.local ", 8765, " secret-key "))
        assertFalse(AutoConnectRules.hasSavedConfig("", 8765, "secret-key"))
        assertFalse(AutoConnectRules.hasSavedConfig("192.168.1.42", 0, "secret-key"))
        assertFalse(AutoConnectRules.hasSavedConfig("192.168.1.42", 8765, ""))
    }
}
