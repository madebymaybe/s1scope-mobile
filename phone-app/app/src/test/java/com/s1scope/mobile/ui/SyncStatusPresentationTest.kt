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
    fun `away while the relay is first connecting shows a generic reconnecting state`() {
        // Generic on purpose: naming the attempt endpoint here alternated
        // the pill every local -> relay pre-auth cycle (anti-flicker).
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

        assertEquals("Reconnecting…", card.label)
        assertNotEquals(TelemetryConnectionTone.ERROR, card.tone)
    }

    @Test
    fun `connecting labels do not alternate with the attempted endpoint`() {
        val localAttempt = telemetry(
            isLanConnected = false,
            telemetryStatus = null,
            syncStatus = SyncStatus(
                running = true,
                phase = SyncPhase.CONNECTING,
                transportKind = SyncTransportKind.LOCAL_SCOOTER,
                endpointHost = "192.168.1.42",
                endpointPort = 50052,
            ),
        )
        val relayAttempt = telemetry(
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

        // The exact cycle seen in the filed logs must present identically.
        assertEquals(localAttempt.label, relayAttempt.label)
        assertEquals(localAttempt.tone, relayAttempt.tone)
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
        // No successful sample in hand at all (beyond any grace to hold):
        // the genuine error case. A *recent* success + one failure is now
        // damped to streaming instead (see the grace-window tests below).
        val card = telemetry(
            isLanConnected = true,
            lastPollFailed = true,
            syncStatus = SyncStatus(),
            hasConfiguredSession = false,
            hasScooterSample = false,
            lastPollAtMillis = null,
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
    fun `local sync connected with a sample beyond the grace window waits for live data`() {
        val card = telemetry(
            isLanConnected = true,
            telemetryStatus = "active",
            syncStatus = localSyncing,
            hasScooterSample = true,
            lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_GRACE_MS - 1L,
        )

        assertEquals("Local sync connected · waiting for live data", card.label)
        assertNotEquals(TelemetryConnectionTone.SUCCESS, card.tone)
    }

    @Test
    fun `a single failed poll within the grace window stays streaming`() {
        // Field logs: polls occasionally time out (5s) between successes.
        // The old lastPollFailed short-circuit flipped the pill to the
        // waiting label on that one beat and back on the next success.
        val card = telemetry(
            isLanConnected = true,
            lastPollFailed = true,
            telemetryStatus = "active",
            syncStatus = localSyncing,
            hasScooterSample = true,
            lastPollAtMillis = NOW_MILLIS - 1_000L,
        )

        assertEquals("Connected · streaming", card.label)
        assertEquals(TelemetryConnectionTone.SUCCESS, card.tone)
    }

    @Test
    fun `repeated failures beyond the grace window transition out of streaming`() {
        val card = telemetry(
            isLanConnected = true,
            lastPollFailed = true,
            telemetryStatus = "active",
            syncStatus = localSyncing,
            hasScooterSample = true,
            lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_GRACE_MS - 1L,
        )

        assertEquals("Local sync connected · waiting for live data", card.label)
        assertNotEquals(TelemetryConnectionTone.SUCCESS, card.tone)
    }

    @Test
    fun `a sample exactly at the grace boundary still streams`() {
        val card = telemetry(
            isLanConnected = true,
            telemetryStatus = "active",
            syncStatus = localSyncing,
            hasScooterSample = true,
            lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_GRACE_MS,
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
            lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_GRACE_MS - 1L,
        )

        assertNotEquals("Connected · streaming", card.label)
        assertNotEquals("Connected · vehicle asleep", card.label)
        assertNotEquals("Connected · waiting for data", card.label)
        assertEquals("Local sync connected · waiting for live data", card.label)
    }

    @Test
    fun `freshness helper requires a present sample within the grace window`() {
        assertTrue(
            hasFreshLiveSample(
                hasScooterSample = true,
                lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_GRACE_MS,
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
                lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_GRACE_MS - 1L,
                nowMillis = NOW_MILLIS,
                lastPollFailed = false,
            )
        )
        // One failed beat no longer disqualifies a recent success; the age
        // bound above is what drops a truly stale sample.
        assertTrue(
            hasFreshLiveSample(
                hasScooterSample = true,
                lastPollAtMillis = NOW_MILLIS - 7_000L,
                nowMillis = NOW_MILLIS,
                lastPollFailed = true,
            )
        )
    }

    // --- freshness transition scheduling (single-delay tick) ----------------

    // --- poll landing after the UI tick (negative age) -----------------------
    //
    // The filed flicker: the tick state is refreshed by a LaunchedEffect
    // *after* the composition in which a just-landed poll first appears,
    // so that one frame judged the poll against a now slightly *before*
    // lastPollAt. The old `0..GRACE` bound read it as stale ("Local sync
    // connected · waiting for live data") and the effect's tick bump flipped
    // it back ("Connected · vehicle asleep") ~25ms later, every poll.

    @Test
    fun `poll landing after the UI tick stays fresh`() {
        // Tick 25ms (then a full 5s) before the poll timestamp: a poll
        // that landed after the last tick, on the same phone clock.
        assertTrue(
            hasFreshLiveSample(
                hasScooterSample = true,
                lastPollAtMillis = NOW_MILLIS + 25L,
                nowMillis = NOW_MILLIS,
                lastPollFailed = false,
            )
        )
        assertTrue(
            hasFreshLiveSample(
                hasScooterSample = true,
                lastPollAtMillis = NOW_MILLIS + 5_000L,
                nowMillis = NOW_MILLIS,
                lastPollFailed = true,
            )
        )
    }

    @Test
    fun `simulated poll-after-tick sequence does not flip the pill`() {
        // Vehicle asleep on LAN with local sync up: the exact field state.
        // Frame 1: poll lands, tick not yet bumped (now < polledAt).
        // Frame 2: the tick effect has bumped now past the poll.
        fun frame(nowMillis: Long) = telemetry(
            isLanConnected = true,
            telemetryStatus = "vehicle_asleep",
            syncStatus = localSyncing,
            hasScooterSample = true,
            lastPollAtMillis = NOW_MILLIS + 25L,
            nowMillis = nowMillis,
        )

        val first = frame(NOW_MILLIS)
        val second = frame(NOW_MILLIS + 50L)

        assertEquals("Connected · vehicle asleep", first.label)
        assertEquals(first.label, second.label)
        assertEquals(first.tone, second.tone)
        assertEquals(first, second)
    }

    @Test
    fun `genuinely stale sample transitions exactly once at the grace boundary`() {
        // Feeding the presentation frame-by-frame across the boundary:
        // fresh (including straight after a poll-after-tick frame), then
        // one single transition to the waiting label — never back and forth.
        val polledAt = NOW_MILLIS + 25L
        fun frame(nowMillis: Long) = telemetry(
            isLanConnected = true,
            telemetryStatus = "vehicle_asleep",
            syncStatus = localSyncing,
            hasScooterSample = true,
            lastPollAtMillis = polledAt,
            nowMillis = nowMillis,
        )

        val labels = listOf(
            frame(NOW_MILLIS).label, // tick before the poll landed
            frame(polledAt).label, // tick bumped to the poll
            frame(polledAt + LIVE_TELEMETRY_GRACE_MS).label, // inclusive boundary
            frame(polledAt + LIVE_TELEMETRY_GRACE_MS + 1L).label, // expired
            frame(polledAt + LIVE_TELEMETRY_GRACE_MS + 5_000L).label, // stays expired
        )

        assertEquals(
            listOf(
                "Connected · vehicle asleep",
                "Connected · vehicle asleep",
                "Connected · vehicle asleep",
                "Local sync connected · waiting for live data",
                "Local sync connected · waiting for live data",
            ),
            labels,
        )
        val transitions = labels.zipWithNext().count { (a, b) -> a != b }
        assertEquals(1, transitions)
    }

    @Test
    fun `effective freshness now is never older than the samples judged`() {
        // Poll landed after the tick: now follows the poll.
        assertEquals(
            NOW_MILLIS + 25L,
            effectiveFreshnessNowMillis(
                nowMillis = NOW_MILLIS,
                lastPollAtMillis = NOW_MILLIS + 25L,
                liveReceivedAtMillis = NOW_MILLIS - 1_000L,
            ),
        )
        // Live frame received after the tick: now follows the receipt.
        assertEquals(
            NOW_MILLIS + 40L,
            effectiveFreshnessNowMillis(
                nowMillis = NOW_MILLIS,
                lastPollAtMillis = NOW_MILLIS - 2_000L,
                liveReceivedAtMillis = NOW_MILLIS + 40L,
            ),
        )
        // Tick already newest (incl. the steady polling case): unchanged.
        assertEquals(
            NOW_MILLIS,
            effectiveFreshnessNowMillis(
                nowMillis = NOW_MILLIS,
                lastPollAtMillis = NOW_MILLIS - 1_000L,
                liveReceivedAtMillis = NOW_MILLIS - 500L,
            ),
        )
        assertEquals(
            NOW_MILLIS,
            effectiveFreshnessNowMillis(
                nowMillis = NOW_MILLIS,
                lastPollAtMillis = null,
                liveReceivedAtMillis = null,
            ),
        )
    }

    @Test
    fun `stale transition delay for a poll ahead of the tick wakes at its absolute deadline`() {
        // PolledAt 25ms ahead of the tick: the wake is grace + lag + 1ms
        // from the tick, i.e. still polledAt + grace + 1 in absolute time.
        assertEquals(
            LIVE_TELEMETRY_GRACE_MS + 25L + 1L,
            staleTransitionDelayMillis(
                lastPollAtMillis = NOW_MILLIS + 25L,
                nowMillis = NOW_MILLIS,
            ),
        )
    }

    @Test
    fun `stale transition delay schedules one wake at the grace boundary`() {
        // Polled 5s ago: wake when the 20s grace expires (+1ms past the
        // inclusive boundary), not on a 1s tick loop.
        assertEquals(
            LIVE_TELEMETRY_GRACE_MS - 5_000L + 1L,
            staleTransitionDelayMillis(
                lastPollAtMillis = NOW_MILLIS - 5_000L,
                nowMillis = NOW_MILLIS,
            ),
        )
        // Exactly at the boundary: still fresh for 1 more millisecond.
        assertEquals(
            1L,
            staleTransitionDelayMillis(
                lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_GRACE_MS,
                nowMillis = NOW_MILLIS,
            ),
        )
        // Already stale or never polled: no wake scheduled.
        assertNull(
            staleTransitionDelayMillis(
                lastPollAtMillis = NOW_MILLIS - LIVE_TELEMETRY_GRACE_MS - 1L,
                nowMillis = NOW_MILLIS,
            )
        )
        assertNull(staleTransitionDelayMillis(lastPollAtMillis = null, nowMillis = NOW_MILLIS))
    }

    // --- presented (authenticated) transport tracking -----------------------

    private fun status(
        connected: Boolean,
        kind: SyncTransportKind,
        running: Boolean = true,
        batchesReceived: Long = 0,
    ) = SyncStatus(
        running = running,
        connected = connected,
        phase = if (connected) SyncPhase.SYNCING else SyncPhase.BACKOFF,
        transportKind = kind,
        endpointHost = if (kind == SyncTransportKind.RELAY) "95.135.166.158" else "192.168.1.42",
        endpointPort = if (kind == SyncTransportKind.RELAY) 50051 else 50052,
        batchesReceived = batchesReceived,
    )

    @Test
    fun `presented transport follows authentication and survives attempt cycling`() {
        val tracker = PresentedTransportTracker()

        // Never authenticated: nothing may be named.
        assertNull(tracker.update(status(connected = false, SyncTransportKind.LOCAL_SCOOTER)))

        // Authenticated via relay: relay is presented.
        val relay = tracker.update(status(connected = true, SyncTransportKind.RELAY))
        assertEquals(SyncTransportKind.RELAY, relay?.kind)
        assertEquals("Relay · 95.135.166.158:50051", relay?.label)

        // The filed cycle: local pre-auth timeout, relay unavailable,
        // local again — all disconnected. The presented transport must
        // not alternate with the attempts.
        assertEquals(relay, tracker.update(status(connected = false, SyncTransportKind.LOCAL_SCOOTER)))
        assertEquals(relay, tracker.update(status(connected = false, SyncTransportKind.RELAY)))
        assertEquals(relay, tracker.update(status(connected = false, SyncTransportKind.LOCAL_SCOOTER)))

        // Only a new authentication switches the presented transport.
        val local = tracker.update(status(connected = true, SyncTransportKind.LOCAL_SCOOTER))
        assertEquals(SyncTransportKind.LOCAL_SCOOTER, local?.kind)
        assertEquals("Local scooter · 192.168.1.42:50052", local?.label)

        // Sync stopped: nothing is presented any more.
        assertNull(
            tracker.update(
                status(
                    connected = false,
                    kind = SyncTransportKind.LOCAL_SCOOTER,
                    running = false,
                )
            )
        )
    }

    @Test
    fun `connection inputs exclude high-frequency counters`() {
        val presented = PresentedTransport(SyncTransportKind.RELAY, "95.135.166.158", 50051)
        val a = connectionSyncInputs(
            status(connected = true, SyncTransportKind.RELAY, batchesReceived = 1),
            presented,
        )
        val b = connectionSyncInputs(
            status(connected = true, SyncTransportKind.RELAY, batchesReceived = 999),
            presented,
        )

        // Distinct-until-changed on these inputs must stay silent across
        // batch-counter-only updates, so the home card does not recompose.
        assertEquals(a, b)
        assertEquals("Relay · 95.135.166.158:50051", a.presentedTransportLabel)
        assertEquals(SyncTransportKind.RELAY, a.toSyncStatus().transportKind)
    }

    @Test
    fun `backoff wording follows the presented transport, not the attempt`() {
        val backoff = SyncStatus(
            running = true,
            phase = SyncPhase.BACKOFF,
            reconnectReason = ReconnectReason.TRANSIENT_ERROR,
            transportKind = SyncTransportKind.RELAY,
            endpointHost = "95.135.166.158",
            endpointPort = 50051,
        )

        // Last authenticated via the local scooter: generic wording even
        // though the current (failing) attempt names the relay.
        val localPresented = telemetryConnectionPresentation(
            isLanConnected = false,
            isAutoConnecting = false,
            lastPollFailed = true,
            telemetryStatus = null,
            syncStatus = backoff,
            hasConfiguredSession = true,
            presentedTransport = PresentedTransport(
                SyncTransportKind.LOCAL_SCOOTER, "192.168.1.42", 50052,
            ),
        )
        assertEquals("Reconnecting…", localPresented.label)

        // Last authenticated via the relay: the away/relay wording.
        val relayPresented = telemetryConnectionPresentation(
            isLanConnected = false,
            isAutoConnecting = false,
            lastPollFailed = true,
            telemetryStatus = null,
            syncStatus = backoff,
            hasConfiguredSession = true,
            presentedTransport = PresentedTransport(
                SyncTransportKind.RELAY, "95.135.166.158", 50051,
            ),
        )
        assertEquals("Away · relay reconnecting", relayPresented.label)
    }

    // --- connection-pill hysteresis ------------------------------------------
    //
    // Belt-and-braces behind the freshness clamps: a candidate that
    // differs from the presented pill must persist ~500ms (or be a
    // terminal error) before it may be presented, so a single-frame
    // candidate can never flip the pill or the TelemetryUi log.

    private val asleepPresentation = TelemetryConnectionPresentation(
        label = "Connected · vehicle asleep",
        tone = TelemetryConnectionTone.WARNING,
    )
    private val waitingPresentation = TelemetryConnectionPresentation(
        label = "Local sync connected · waiting for live data",
        detail = "Local sync is connected, but live telemetry has not arrived yet.",
        tone = TelemetryConnectionTone.INFO,
    )
    private val streamingPresentation = TelemetryConnectionPresentation(
        label = "Connected · streaming",
        tone = TelemetryConnectionTone.SUCCESS,
    )
    private val errorPresentation = TelemetryConnectionPresentation(
        label = "Reconnecting…",
        tone = TelemetryConnectionTone.ERROR,
    )

    @Test
    fun `hysteresis presents the first candidate immediately`() {
        val tracker = ConnectionPresentationTracker()

        assertEquals(
            asleepPresentation,
            tracker.update(asleepPresentation, NOW_MILLIS),
        )
        assertNull(tracker.pendingCandidate())
        assertEquals(asleepPresentation, tracker.current())
    }

    @Test
    fun `hysteresis swallows a single-frame candidate without presenting it`() {
        val tracker = ConnectionPresentationTracker()
        tracker.update(asleepPresentation, NOW_MILLIS)

        // The filed ~25ms flip to the waiting label and straight back.
        assertEquals(
            asleepPresentation,
            tracker.update(waitingPresentation, NOW_MILLIS + 25L),
        )
        assertEquals(waitingPresentation, tracker.pendingCandidate())
        assertEquals(
            asleepPresentation,
            tracker.update(asleepPresentation, NOW_MILLIS + 50L),
        )
        assertNull(tracker.pendingCandidate())
        assertEquals(asleepPresentation, tracker.current())
    }

    @Test
    fun `hysteresis presents a persistent candidate only after the hold`() {
        val tracker = ConnectionPresentationTracker()
        tracker.update(asleepPresentation, NOW_MILLIS)

        assertEquals(
            asleepPresentation,
            tracker.update(waitingPresentation, NOW_MILLIS + 100L),
        )
        assertEquals(
            asleepPresentation,
            tracker.update(
                waitingPresentation,
                NOW_MILLIS + 100L + CONNECTION_PRESENTATION_HYSTERESIS_MS - 1L,
            ),
        )
        assertEquals(
            waitingPresentation,
            tracker.update(
                waitingPresentation,
                NOW_MILLIS + 100L + CONNECTION_PRESENTATION_HYSTERESIS_MS,
            ),
        )
        assertNull(tracker.pendingCandidate())
        assertEquals(waitingPresentation, tracker.current())
    }

    @Test
    fun `hysteresis restarts the hold when the pending candidate changes`() {
        val tracker = ConnectionPresentationTracker()
        tracker.update(asleepPresentation, NOW_MILLIS)
        tracker.update(waitingPresentation, NOW_MILLIS + 100L)

        // A different candidate replaces the pending one: its own clock
        // starts, so the elapsed time against the first does not count.
        assertEquals(
            asleepPresentation,
            tracker.update(streamingPresentation, NOW_MILLIS + 400L),
        )
        assertEquals(
            asleepPresentation,
            tracker.update(
                streamingPresentation,
                NOW_MILLIS + 100L + CONNECTION_PRESENTATION_HYSTERESIS_MS,
            ),
        )
        assertEquals(
            streamingPresentation,
            tracker.update(
                streamingPresentation,
                NOW_MILLIS + 400L + CONNECTION_PRESENTATION_HYSTERESIS_MS,
            ),
        )
    }

    @Test
    fun `hysteresis presents a terminal error candidate immediately`() {
        val tracker = ConnectionPresentationTracker()
        tracker.update(asleepPresentation, NOW_MILLIS)
        tracker.update(waitingPresentation, NOW_MILLIS + 100L)

        assertEquals(
            errorPresentation,
            tracker.update(errorPresentation, NOW_MILLIS + 110L),
        )
        assertNull(tracker.pendingCandidate())
        assertEquals(errorPresentation, tracker.current())
    }

    private companion object {
        const val NOW_MILLIS = 100_000L
    }
}
