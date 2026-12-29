package com.s1scope.mobile.ui

import com.s1scope.mobile.data.ScooterLocationUri
import com.s1scope.mobile.data.ScooterState
import com.s1scope.mobile.data.StateParser
import com.s1scope.mobile.data.sync.LIVE_TELEMETRY_FRESHNESS_WINDOW_MS
import com.s1scope.mobile.data.sync.LiveTelemetryState
import com.s1scope.mobile.data.sync.SyncPhase
import com.s1scope.mobile.data.sync.SyncStatus
import com.s1scope.mobile.data.sync.SyncTransportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Display precedence and presentation for ephemeral live-stream samples:
 * fresh LAN wins, else a fresh live-stream sample (relay or local sync),
 * else last-known LAN values — with stale live-stream samples never shown
 * as live. Pure JVM tests over the selector/presentation functions.
 */
class LiveTelemetryPresentationTest {

    private val lanState = ScooterState(
        connected = true,
        telemetryStatus = "active",
        speedKmh = 11.0,
        batteryPercent = 55.0,
        latitude = 48.1,
        longitude = 11.5,
    )
    private val liveState = ScooterState(
        connected = true,
        telemetryStatus = "active",
        speedKmh = 66.0,
        batteryPercent = 77.0,
        latitude = 51.5074,
        longitude = -0.1278,
    )

    private fun live(
        sentAtMillis: Long = NOW_MILLIS - 1_000,
        receivedAtMillis: Long = NOW_MILLIS - 500,
        state: ScooterState = liveState,
        transportKind: SyncTransportKind? = SyncTransportKind.RELAY,
    ) = LiveTelemetryState(
        state = state,
        sentAtMillis = sentAtMillis,
        receivedAtMillis = receivedAtMillis,
        scooterIdHex = "101112131415161718191a1b1c1d1e1f",
        transportKind = transportKind,
    )

    private fun select(
        lanState: ScooterState? = this.lanState,
        lanLastPollAtMillis: Long? = NOW_MILLIS - 30_000,
        nowMillis: Long = NOW_MILLIS,
        liveTelemetry: LiveTelemetryState? = live(),
    ) = selectDisplayedTelemetry(
        lanState = lanState,
        lanLastPollAtMillis = lanLastPollAtMillis,
        nowMillis = nowMillis,
        liveTelemetry = liveTelemetry,
    )

    // --- precedence -----------------------------------------------------------

    @Test
    fun `fresh LAN wins over a fresh relay live sample`() {
        val displayed = select(lanLastPollAtMillis = NOW_MILLIS - 1_000)

        assertEquals(DisplayedTelemetrySource.LAN_LIVE, displayed.source)
        assertEquals(lanState, displayed.state)
        assertNull(displayed.liveTelemetry)
    }

    @Test
    fun `fresh relay live wins over a stale LAN sample`() {
        val displayed = select(lanLastPollAtMillis = NOW_MILLIS - 30_000)

        assertEquals(DisplayedTelemetrySource.LIVE_STREAM, displayed.source)
        assertEquals(liveState, displayed.state)
        assertEquals(SyncTransportKind.RELAY, displayed.liveTelemetry?.transportKind)
    }

    @Test
    fun `fresh relay live wins when there is no LAN sample at all`() {
        val displayed = select(lanState = null, lanLastPollAtMillis = null)

        assertEquals(DisplayedTelemetrySource.LIVE_STREAM, displayed.source)
        assertEquals(liveState, displayed.state)
    }

    @Test
    fun `stale received relay live is ignored in favour of last known LAN`() {
        // Received 20s ago (outside the 15s window), sent 20s ago: the
        // sample aged out after receipt and must fall back, never show live.
        val stale = live(
            sentAtMillis = NOW_MILLIS - 20_000,
            receivedAtMillis = NOW_MILLIS - 20_000,
        )
        val displayed = select(liveTelemetry = stale)

        assertEquals(DisplayedTelemetrySource.LAN_LAST_KNOWN, displayed.source)
        assertEquals(lanState, displayed.state)
    }

    @Test
    fun `stale received relay live with no LAN sample shows nothing`() {
        val stale = live(
            sentAtMillis = NOW_MILLIS - 20_000,
            receivedAtMillis = NOW_MILLIS - 20_000,
        )
        val displayed = select(
            lanState = null,
            lanLastPollAtMillis = null,
            liveTelemetry = stale,
        )

        assertEquals(DisplayedTelemetrySource.NONE, displayed.source)
        assertNull(displayed.state)
    }

    @Test
    fun `old sent_at with a fresh receipt is ignored as stale`() {
        // Received just now but sent a minute ago (sane timestamp, already
        // past the window): freshness by sent_at rejects it at display too.
        val staleSent = live(sentAtMillis = NOW_MILLIS - 60_000, receivedAtMillis = NOW_MILLIS)
        val displayed = select(liveTelemetry = staleSent)

        assertEquals(DisplayedTelemetrySource.LAN_LAST_KNOWN, displayed.source)
        assertEquals(lanState, displayed.state)
    }

    @Test
    fun `last known LAN is shown when there is no live sample`() {
        val displayed = select(liveTelemetry = null)

        assertEquals(DisplayedTelemetrySource.LAN_LAST_KNOWN, displayed.source)
        assertEquals(lanState, displayed.state)
        assertEquals(NOW_MILLIS - 30_000, displayed.observedAtMillis)
    }

    @Test
    fun `last synced summary is shown only when no LAN or live state exists`() {
        val syncedState = ScooterState(batteryPercent = 64.5, packVoltage = 58.2)
        val synced = LastSyncedTelemetry(state = syncedState, syncedAtMillis = NOW_MILLIS - 7_200_000)
        val stale = live(
            sentAtMillis = NOW_MILLIS - 20_000,
            receivedAtMillis = NOW_MILLIS - 20_000,
        )

        // No LAN sample and no fresh live frame: the synced summary fills in.
        val displayed = selectDisplayedTelemetry(
            lanState = null,
            lanLastPollAtMillis = null,
            nowMillis = NOW_MILLIS,
            liveTelemetry = stale,
            lastSynced = synced,
        )
        assertEquals(DisplayedTelemetrySource.LAST_SYNCED, displayed.source)
        assertEquals(syncedState, displayed.state)
        assertEquals(synced.syncedAtMillis, displayed.observedAtMillis)

        // A persisted last-known LAN state still wins over the synced summary.
        val withKnown = selectDisplayedTelemetry(
            lanState = lanState,
            lanLastPollAtMillis = NOW_MILLIS - 7_200_000,
            nowMillis = NOW_MILLIS,
            liveTelemetry = null,
            lastSynced = synced,
        )
        assertEquals(DisplayedTelemetrySource.LAN_LAST_KNOWN, withKnown.source)
        assertEquals(lanState, withKnown.state)
    }

    // --- freshness window -------------------------------------------------------

    @Test
    fun `live sample exactly at the freshness boundary is fresh and one ms later is not`() {
        val sample = live(
            sentAtMillis = NOW_MILLIS - LIVE_TELEMETRY_FRESHNESS_WINDOW_MS,
            receivedAtMillis = NOW_MILLIS - LIVE_TELEMETRY_FRESHNESS_WINDOW_MS,
        )

        assertTrue(sample.isFreshAt(NOW_MILLIS))
        assertFalse(sample.isFreshAt(NOW_MILLIS + LIVE_TELEMETRY_FRESHNESS_WINDOW_MS + 1))
        assertEquals(
            NOW_MILLIS - LIVE_TELEMETRY_FRESHNESS_WINDOW_MS + LIVE_TELEMETRY_FRESHNESS_WINDOW_MS,
            sample.freshnessDeadlineMillis(),
        )
    }

    @Test
    fun `insane sent_at falls back to the receive time`() {
        // Unset (0) and far-future timestamps are not sane sending times:
        // freshness is then governed by when the phone received the frame.
        val unset = live(sentAtMillis = 0, receivedAtMillis = NOW_MILLIS - 1_000)
        val farFuture = live(
            sentAtMillis = NOW_MILLIS + 86_400_000,
            receivedAtMillis = NOW_MILLIS - 1_000,
        )

        assertFalse(unset.isSentAtSane())
        assertFalse(farFuture.isSentAtSane())
        assertTrue(unset.isFreshAt(NOW_MILLIS))
        assertTrue(farFuture.isFreshAt(NOW_MILLIS))
    }

    @Test
    fun `sent_at slightly in the future within skew tolerance is fresh`() {
        val sample = live(
            sentAtMillis = NOW_MILLIS + 5_000,
            receivedAtMillis = NOW_MILLIS,
        )

        assertTrue(sample.isSentAtSane())
        assertTrue(sample.isFreshAt(NOW_MILLIS))
    }

    // --- sample landing after the UI tick (negative age) ---------------------
    //
    // Same one-frame race as the LAN poll: the tick is refreshed by an
    // effect after the composition that first carries a just-received
    // frame, so that frame was judged against a now before its
    // received_at and read stale (0..window lower bound) for one frame.

    @Test
    fun `live sample received after the UI tick is fresh at that tick`() {
        val sample = live(
            sentAtMillis = NOW_MILLIS - 500,
            receivedAtMillis = NOW_MILLIS + 25,
        )

        assertTrue(sample.isFreshAt(NOW_MILLIS))
        // And the selector shows it (never a one-frame NONE/last-known).
        val displayed = select(nowMillis = NOW_MILLIS, liveTelemetry = sample)
        assertEquals(DisplayedTelemetrySource.LIVE_STREAM, displayed.source)
    }

    @Test
    fun `simulated relay-live tick sequence does not blink the source`() {
        // Frame 1: frame received, tick not yet bumped. Frame 2: tick
        // bumped. Frame 3: tick at the window boundary. Frame 4: expired
        // — exactly one transition, to last-known LAN.
        val sample = live(
            sentAtMillis = NOW_MILLIS,
            receivedAtMillis = NOW_MILLIS + 25,
        )
        val sources = listOf(
            NOW_MILLIS,
            NOW_MILLIS + 50,
            sample.freshnessDeadlineMillis(),
            sample.freshnessDeadlineMillis() + 1,
        ).map { select(nowMillis = it, liveTelemetry = sample).source }

        assertEquals(
            listOf(
                DisplayedTelemetrySource.LIVE_STREAM,
                DisplayedTelemetrySource.LIVE_STREAM,
                DisplayedTelemetrySource.LIVE_STREAM,
                DisplayedTelemetrySource.LAN_LAST_KNOWN,
            ),
            sources,
        )
    }

    @Test
    fun `sane sent_at ahead of the tick stays fresh while insane sent_at still falls back to receipt`() {
        // Sane vs receipt (within the 60s future tolerance): even when the
        // judging tick sits far before that sent_at, the clamped sent age
        // is fresh — the sanity gate is against received_at, unchanged.
        val skewed = live(
            sentAtMillis = NOW_MILLIS + 50_000,
            receivedAtMillis = NOW_MILLIS,
        )
        assertTrue(skewed.isSentAtSane())
        assertTrue(skewed.isFreshAt(NOW_MILLIS - 20_000))

        // Insane sent_at (a day ahead): still ignored, receipt governs —
        // including a receipt that landed after the judging tick.
        val insane = live(
            sentAtMillis = NOW_MILLIS + 86_400_000,
            receivedAtMillis = NOW_MILLIS + 25,
        )
        assertFalse(insane.isSentAtSane())
        assertTrue(insane.isFreshAt(NOW_MILLIS))
        assertFalse(insane.isFreshAt(NOW_MILLIS + LIVE_TELEMETRY_FRESHNESS_WINDOW_MS + 26))
    }

    @Test
    fun `negative receive age does not extend freshness past the absolute deadline`() {
        // Received 25ms after the tick, sent at the tick: the deadline is
        // the earlier sent+window instant, clamped ages notwithstanding.
        val sample = live(
            sentAtMillis = NOW_MILLIS,
            receivedAtMillis = NOW_MILLIS + 25,
        )

        assertEquals(NOW_MILLIS + LIVE_TELEMETRY_FRESHNESS_WINDOW_MS, sample.freshnessDeadlineMillis())
        assertTrue(sample.isFreshAt(NOW_MILLIS + LIVE_TELEMETRY_FRESHNESS_WINDOW_MS))
        assertFalse(sample.isFreshAt(NOW_MILLIS + LIVE_TELEMETRY_FRESHNESS_WINDOW_MS + 1))
    }

    @Test
    fun `freshness transition wake lands at the live deadline`() {
        // Received 5s ago, sent 5s ago (sane): wake when the 15s window
        // expires, +1ms past the inclusive boundary — a single delay, not
        // a ticking loop.
        val sample = live(
            sentAtMillis = NOW_MILLIS - 5_000,
            receivedAtMillis = NOW_MILLIS - 5_000,
        )
        assertEquals(
            LIVE_TELEMETRY_FRESHNESS_WINDOW_MS - 5_000 + 1,
            nextFreshnessTransitionDelayMillis(
                lastPollAtMillis = null,
                liveTelemetry = sample,
                nowMillis = NOW_MILLIS,
            ),
        )
        // Already stale: no wake scheduled.
        assertNull(
            nextFreshnessTransitionDelayMillis(
                lastPollAtMillis = null,
                liveTelemetry = sample,
                nowMillis = NOW_MILLIS + LIVE_TELEMETRY_FRESHNESS_WINDOW_MS + 1,
            )
        )
    }

    // --- connection-card presentation -------------------------------------------

    private val relaySyncing = SyncStatus(
        running = true,
        connected = true,
        phase = SyncPhase.SYNCING,
        transportKind = SyncTransportKind.RELAY,
        endpointHost = "95.135.166.158",
        endpointPort = 50051,
    )

    private fun presentation(
        isLanConnected: Boolean = false,
        hasFreshLiveStream: Boolean = false,
        liveStreamTransportKind: SyncTransportKind? = null,
        syncStatus: SyncStatus = relaySyncing,
    ) = telemetryConnectionPresentation(
        isLanConnected = isLanConnected,
        isAutoConnecting = false,
        lastPollFailed = true,
        telemetryStatus = "active",
        syncStatus = syncStatus,
        hasConfiguredSession = true,
        hasScooterSample = true,
        lastPollAtMillis = NOW_MILLIS - 1_000,
        nowMillis = NOW_MILLIS,
        hasFreshLiveStream = hasFreshLiveStream,
        liveStreamTransportKind = liveStreamTransportKind,
    )

    @Test
    fun `fresh relay live shows the away relay live state naming the source`() {
        val card = presentation(
            hasFreshLiveStream = true,
            liveStreamTransportKind = SyncTransportKind.RELAY,
        )

        assertEquals("Away · relay live", card.label)
        assertEquals(TelemetryConnectionTone.SUCCESS, card.tone)
        assertTrue(card.detail!!.contains("via relay live"))
    }

    @Test
    fun `fresh live over the local sync endpoint names the local source`() {
        val card = presentation(
            hasFreshLiveStream = true,
            liveStreamTransportKind = SyncTransportKind.LOCAL_SCOOTER,
        )

        assertEquals("Connected · live via local sync", card.label)
        assertTrue(card.detail!!.contains("via local sync"))
    }

    @Test
    fun `stale relay live never shows the relay live state`() {
        // The caller only sets hasFreshLiveStream for a sample inside its
        // window; a stale one presents exactly as the historic away states.
        val card = presentation(hasFreshLiveStream = false)

        assertNotEquals("Away · relay live", card.label)
        assertEquals("Away · relay syncing", card.label)
    }

    @Test
    fun `fresh LAN streaming wins over a fresh relay live sample in the card`() {
        val card = presentation(
            isLanConnected = true,
            hasFreshLiveStream = true,
            liveStreamTransportKind = SyncTransportKind.RELAY,
        )

        assertEquals("Connected · streaming", card.label)
        assertEquals(TelemetryConnectionTone.SUCCESS, card.tone)
    }

    // --- location from a relay-live payload fixture -------------------------------

    @Test
    fun `location fields are visible from a relay live payload`() {
        val payload = """{
          "connected": true,
          "telemetry_status": "active",
          "speed_kmh": 33,
          "battery_percent": 71,
          "latitude": 51.5074,
          "longitude": -0.1278,
          "location_accuracy_m": 4.5,
          "location_altitude_m": 35.2,
          "location_speed_kmh": 12.3,
          "location_bearing_deg": 187.0,
          "location_fix_age_s": 3.0,
          "location_provider": "gps"
        }"""
        val relayLive = live(state = StateParser.parse(payload))
        val displayed = select(lanState = null, lanLastPollAtMillis = null, liveTelemetry = relayLive)

        assertEquals(DisplayedTelemetrySource.LIVE_STREAM, displayed.source)
        val state = displayed.state!!
        assertTrue(ScooterLocationUri.hasFix(state.latitude, state.longitude))
        val rows = locationItems(state, showAdvanced = true)
        assertEquals("51.507400", rows.first { it.first == "Latitude" }.second)
        assertEquals("-0.127800", rows.first { it.first == "Longitude" }.second)
        assertEquals("gps", rows.first { it.first == "Provider" }.second)
        assertEquals(
            "geo:0,0?q=51.507400,-0.127800(S1Scope%20Scooter)",
            ScooterLocationUri.geoUri(state.latitude, state.longitude),
        )
    }

    private companion object {
        const val NOW_MILLIS = 1_700_000_000_000L
    }
}
