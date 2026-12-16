package com.s1scope.mobile.ui

import com.s1scope.mobile.data.sync.ReconnectReason
import com.s1scope.mobile.data.sync.SyncPhase
import com.s1scope.mobile.data.sync.SyncStatus
import com.s1scope.mobile.data.sync.SyncTransportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncStatusPresentationTest {

    @Test
    fun `countdown rounds up and stops at zero`() {
        assertEquals(3L, retryCountdownSeconds(retryAtMillis = 2_500, nowMillis = 0))
        assertEquals(1L, retryCountdownSeconds(retryAtMillis = 1, nowMillis = 0))
        assertEquals(0L, retryCountdownSeconds(retryAtMillis = 1_000, nowMillis = 2_000))
        assertNull(retryCountdownSeconds(retryAtMillis = null, nowMillis = 0))
    }

    @Test
    fun `network change shows a friendly reconnect banner with the countdown`() {
        val status = SyncStatus(
            running = true,
            phase = SyncPhase.BACKOFF,
            reconnectReason = ReconnectReason.NETWORK_CHANGE,
            retryAtMillis = 5_000,
        )

        assertEquals(
            "Reconnecting after network change… Retrying in 3s…",
            syncBanner(status, nowMillis = 2_500),
        )
    }

    @Test
    fun `transient failures never surface as a last error`() {
        val status = SyncStatus(
            running = true,
            phase = SyncPhase.BACKOFF,
            reconnectReason = ReconnectReason.TRANSIENT_ERROR,
            retryAtMillis = 1_000,
        )

        val items = syncStatusItems(status, nowMillis = 0)
        assertTrue(items.none { it.label == "Last error" })
        assertEquals("Reconnecting", items.first { it.label == "Connection" }.value)
        assertEquals("1s", items.first { it.label == "Next retry" }.value)
    }

    @Test
    fun `terminal error is shown as the friendly message`() {
        val status = SyncStatus(
            running = false,
            phase = SyncPhase.ERROR,
            lastError = "The relay rejected this phone. Check the relay settings.",
        )

        assertEquals(
            "The relay rejected this phone. Check the relay settings.",
            syncBanner(status, nowMillis = 0),
        )
        assertEquals(
            "The relay rejected this phone. Check the relay settings.",
            syncStatusItems(status, nowMillis = 0).first { it.label == "Last error" }.value,
        )
    }

    @Test
    fun `connected status has no reconnect rows`() {
        val status = SyncStatus(running = true, connected = true, phase = SyncPhase.SYNCING)

        assertEquals("Connected to the relay.", syncBanner(status, nowMillis = 0))
        assertEquals("Connected", syncStatusItems(status, nowMillis = 0).first().value)
        assertTrue(syncStatusItems(status, nowMillis = 0).none { it.label == "Next retry" })
    }

    @Test
    fun `local scooter transport is named in the banner and the rows`() {
        val status = SyncStatus(
            running = true,
            connected = true,
            phase = SyncPhase.SYNCING,
            transportKind = SyncTransportKind.LOCAL_SCOOTER,
            endpointHost = "192.168.29.93",
            endpointPort = 50052,
        )

        assertEquals(
            "Connected via Local scooter · 192.168.29.93:50052.",
            syncBanner(status, nowMillis = 0),
        )
        assertEquals(
            "Local scooter · 192.168.29.93:50052",
            syncStatusItems(status, nowMillis = 0).first { it.label == "Transport" }.value,
        )
    }

    // --- telemetry (home) connection card: home vs away --------------------

    private fun telemetry(
        isLanConnected: Boolean = true,
        isAutoConnecting: Boolean = false,
        lastPollFailed: Boolean = false,
        telemetryStatus: String? = "active",
        syncStatus: SyncStatus = SyncStatus(),
        hasConfiguredSession: Boolean = true,
        // By default a sample landed 1s ago: genuinely live. Tests for the
        // no-live-sample states pass these explicitly.
        hasScooterSample: Boolean = true,
        lastPollAtMillis: Long? = NOW_MILLIS - 1_000L,
        nowMillis: Long = NOW_MILLIS,
    ) = telemetryConnectionPresentation(
        isLanConnected = isLanConnected,
        isAutoConnecting = isAutoConnecting,
        lastPollFailed = lastPollFailed,
        telemetryStatus = telemetryStatus,
        syncStatus = syncStatus,
        hasConfiguredSession = hasConfiguredSession,
        hasScooterSample = hasScooterSample,
        lastPollAtMillis = lastPollAtMillis,
        nowMillis = nowMillis,
    )

    private val relaySyncing = SyncStatus(
        running = true,
        connected = true,
        phase = SyncPhase.SYNCING,
        transportKind = SyncTransportKind.RELAY,
        endpointHost = "95.135.166.158",
        endpointPort = 50051,
    )

    private val localSyncing = SyncStatus(
        running = true,
        connected = true,
        phase = SyncPhase.SYNCING,
        transportKind = SyncTransportKind.LOCAL_SCOOTER,
        endpointHost = "192.168.1.42",
        endpointPort = 50052,
    )

    @Test
    fun `lan live and streaming shows connected streaming`() {
        val card = telemetry()

        assertEquals("Connected · streaming", card.label)
        assertEquals(TelemetryConnectionTone.SUCCESS, card.tone)
        assertNull(card.detail)
    }

    @Test
    fun `away with the relay syncing shows away relay syncing`() {
        val card = telemetry(
            isLanConnected = false,
            lastPollFailed = true,
            telemetryStatus = null,
            syncStatus = relaySyncing,
        )

        assertEquals("Away · relay syncing", card.label)
        assertNotEquals(TelemetryConnectionTone.ERROR, card.tone)
        assertTrue(card.detail!!.contains("last known"))
    }

    @Test
    fun `away with the relay down shows away relay reconnecting, not an error`() {
        val card = telemetry(
            isLanConnected = false,
            lastPollFailed = true,
            telemetryStatus = null,
            syncStatus = SyncStatus(
                running = true,
                phase = SyncPhase.BACKOFF,
                reconnectReason = ReconnectReason.TRANSIENT_ERROR,
                transportKind = SyncTransportKind.RELAY,
                endpointHost = "95.135.166.158",
                endpointPort = 50051,
            ),
        )

        assertEquals("Away · relay reconnecting", card.label)
        assertNotEquals(TelemetryConnectionTone.ERROR, card.tone)
        assertTrue(card.detail!!.contains("Away from scooter"))
    }

    @Test
    fun `away while the relay is first connecting shows a connecting state`() {
        val card = telemetry(
            isLanConnected = false,
            telemetryStatus = null,
            syncStatus = SyncStatus(
                running = true,
                phase = SyncPhase.AUTHENTICATING,
                transportKind = SyncTransportKind.RELAY,
                endpointHost = "95.135.166.158",
                endpointPort = 50051,
            ),
        )

        assertEquals("Away · connecting via relay…", card.label)
        assertNotEquals(TelemetryConnectionTone.ERROR, card.tone)
    }

    @Test
    fun `startup auto-connect in flight shows connecting`() {
        val card = telemetry(isLanConnected = false, isAutoConnecting = true, telemetryStatus = null)

        assertEquals("Connecting…", card.label)
    }

    @Test
    fun `away with sync stopped shows away from scooter`() {
        val card = telemetry(
            isLanConnected = false,
            telemetryStatus = null,
            syncStatus = SyncStatus(running = false, phase = SyncPhase.DISABLED),
        )

        assertEquals("Away from scooter", card.label)
        assertNotEquals(TelemetryConnectionTone.ERROR, card.tone)
    }

    @Test
    fun `at-home poll failure without a configured away session stays an error`() {
        val card = telemetry(
            isLanConnected = true,
            lastPollFailed = true,
            syncStatus = SyncStatus(),
            hasConfiguredSession = false,
        )

        assertEquals("Reconnecting…", card.label)
        assertEquals(TelemetryConnectionTone.ERROR, card.tone)
    }

    @Test
    fun `relay transport is named while reconnecting`() {
        val status = SyncStatus(
            running = true,
            phase = SyncPhase.BACKOFF,
            reconnectReason = ReconnectReason.NETWORK_CHANGE,
            retryAtMillis = 1_000,
            transportKind = SyncTransportKind.RELAY,
            endpointHost = "95.135.166.158",
            endpointPort = 50051,
        )

        assertEquals(
            "Reconnecting after network change… Retrying in 1s…",
            syncBanner(status, nowMillis = 0),
        )
        assertEquals(
            "Relay · 95.135.166.158:50051",
            syncStatusItems(status, nowMillis = 0).first { it.label == "Transport" }.value,
        )
    }

    // --- telemetry header requires a fresh live sample -----------------------
    //
    // The reported bug: relay sync reselecting the local scooter after a
    // Wi-Fi return authenticated the sync stream while no LAN poll had ever
    // landed in this process (away startup), yet the card claimed
    // "Connected · streaming" over a "Waiting for scooter data…" body.

    @Test
    fun `local sync connected without any live sample waits for live data`() {
        val card = telemetry(
            isLanConnected = false,
            telemetryStatus = null,
            syncStatus = localSyncing,
            hasScooterSample = false,
            lastPollAtMillis = null,
        )

        assertEquals("Local sync connected · waiting for live data", card.label)
        assertNotEquals(TelemetryConnectionTone.SUCCESS, card.tone)
        assertTrue(card.detail!!.contains("Reconnecting live telemetry"))
    }

    @Test
    fun `local sync connected with a sample but no poll time waits for live data`() {
        val card = telemetry(
            isLanConnected = false,
            telemetryStatus = null,
            syncStatus = localSyncing,
            hasScooterSample = true,
            lastPollAtMillis = null,
        )

        assertEquals("Local sync connected · waiting for live data", card.label)
        assertNotEquals(TelemetryConnectionTone.SUCCESS, card.tone)
    }

    @Test
    fun `local sync connected with a stale sample waits for live data`() {
        val card = telemetry(
            isLanConnected = true,
            telemetryStatus = "active",
            syncStatus = localSyncing,
            hasScooterSample = true,
            lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_MAX_AGE_MS - 1L,
        )

        assertEquals("Local sync connected · waiting for live data", card.label)
        assertNotEquals(TelemetryConnectionTone.SUCCESS, card.tone)
    }

    @Test
    fun `a failed last poll is never streaming even over local sync`() {
        val card = telemetry(
            isLanConnected = true,
            lastPollFailed = true,
            telemetryStatus = "active",
            syncStatus = localSyncing,
            hasScooterSample = true,
            lastPollAtMillis = NOW_MILLIS - 1_000L,
        )

        assertEquals("Local sync connected · waiting for live data", card.label)
        assertNotEquals(TelemetryConnectionTone.SUCCESS, card.tone)
    }

    @Test
    fun `a sample exactly at the freshness boundary still streams`() {
        val card = telemetry(
            isLanConnected = true,
            telemetryStatus = "active",
            syncStatus = localSyncing,
            hasScooterSample = true,
            lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_MAX_AGE_MS,
        )

        assertEquals("Connected · streaming", card.label)
        assertEquals(TelemetryConnectionTone.SUCCESS, card.tone)
    }

    @Test
    fun `lan connected with a stale sample does not claim streaming or waiting-for-data`() {
        // LAN-live labels (streaming / vehicle asleep / waiting for data)
        // all require the fresh sample; with local sync up the honest
        // waiting label is what remains.
        val card = telemetry(
            isLanConnected = true,
            telemetryStatus = "vehicle_asleep",
            syncStatus = localSyncing,
            hasScooterSample = true,
            lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_MAX_AGE_MS - 1L,
        )

        assertNotEquals("Connected · streaming", card.label)
        assertNotEquals("Connected · vehicle asleep", card.label)
        assertNotEquals("Connected · waiting for data", card.label)
        assertEquals("Local sync connected · waiting for live data", card.label)
    }

    @Test
    fun `freshness helper requires a present recent unfailed sample`() {
        assertTrue(
            hasFreshLiveSample(
                hasScooterSample = true,
                lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_MAX_AGE_MS,
                nowMillis = NOW_MILLIS,
                lastPollFailed = false,
            )
        )
        assertFalse(
            hasFreshLiveSample(
                hasScooterSample = false,
                lastPollAtMillis = NOW_MILLIS,
                nowMillis = NOW_MILLIS,
                lastPollFailed = false,
            )
        )
        assertFalse(
            hasFreshLiveSample(
                hasScooterSample = true,
                lastPollAtMillis = null,
                nowMillis = NOW_MILLIS,
                lastPollFailed = false,
            )
        )
        assertFalse(
            hasFreshLiveSample(
                hasScooterSample = true,
                lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_MAX_AGE_MS - 1L,
                nowMillis = NOW_MILLIS,
                lastPollFailed = false,
            )
        )
        assertFalse(
            hasFreshLiveSample(
                hasScooterSample = true,
                lastPollAtMillis = NOW_MILLIS,
                nowMillis = NOW_MILLIS,
                lastPollFailed = true,
            )
        )
    }

    private companion object {
        const val NOW_MILLIS = 100_000L
    }
}
