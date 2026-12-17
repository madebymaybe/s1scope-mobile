package com.s1scope.mobile.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.s1scope.mobile.AppViewModel
import com.s1scope.mobile.data.ScooterLocationUri
import com.s1scope.mobile.data.ScooterState
import com.s1scope.mobile.log.AppLog
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TelemetryScreen(
    viewModel: AppViewModel,
    onHistory: () -> Unit,
    onRelay: () -> Unit,
    onSettings: () -> Unit,
) {
    // Polling runs in-process while the app is open; resuming only re-arms
    // that (plus the foreground service if a local ride is already active).
    // Leaving the screen must never stop an active ride.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.startPolling()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Live telemetry") },
                actions = {
                    TextButton(onClick = onSettings) { Text("Settings") }
                    TextButton(onClick = onHistory) { Text("History") }
                    TextButton(onClick = onRelay) { Text("Relay") }
                    TextButton(onClick = { viewModel.disconnect() }) { Text("Disconnect") }
                },
            )
        },
    ) { padding ->
        // Ephemeral live-stream sample (local sync endpoint or relay), layered
        // under a fresh LAN poll by selectDisplayedTelemetry: fresh LAN wins,
        // else a fresh live-stream sample (received/sent within the 15s
        // window) is shown — location included — else last-known LAN values.
        // Live-stream samples are display-only: nothing here records them.
        val liveTelemetry by viewModel.latestLiveState.collectAsState()
        // Freshness transitions exactly once, at a window boundary: refresh
        // the clock when a poll or a live frame lands, then sleep in a single
        // delay until the earliest expiry (LAN grace or live-stream window)
        // instead of ticking every second. When the live-stream sample ages
        // out its wake recomputes the displayed source back to last-known LAN.
        var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
        val lastPollAt = viewModel.lastPollAt
        LaunchedEffect(lastPollAt, liveTelemetry?.receivedAtMillis, liveTelemetry?.sentAtMillis) {
            val now = System.currentTimeMillis()
            nowMillis = now
            val waitMs = nextFreshnessTransitionDelayMillis(lastPollAt, liveTelemetry, now)
                ?: return@LaunchedEffect
            delay(waitMs)
            nowMillis = System.currentTimeMillis()
        }
        // The tick above is only refreshed by the effect *after* this
        // composition, so a poll/frame that landed after the last tick
        // would be judged against an older now for one frame (the
        // ~25ms pill flicker on every poll). Judge this composition
        // against a now that is never older than the samples it carries
        // — derived in-composition from the sample times themselves, no
        // tick loop. The scooter's sent_at is excluded on purpose (its
        // clock skew must not age out the receive window; see
        // effectiveFreshnessNowMillis); the freshness functions also
        // clamp negative ages, so this and those agree.
        val effectiveNowMillis = effectiveFreshnessNowMillis(
            nowMillis = nowMillis,
            lastPollAtMillis = lastPollAt,
            liveReceivedAtMillis = liveTelemetry?.receivedAtMillis,
        )
        val displayedTelemetry = selectDisplayedTelemetry(
            lanState = viewModel.scooterState,
            lanLastPollAtMillis = lastPollAt,
            nowMillis = effectiveNowMillis,
            liveTelemetry = liveTelemetry,
            lastPollFailed = viewModel.lastPollFailed,
        )
        val state = displayedTelemetry.state
        LazyColumn(
            modifier = Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Stable keys: a new ScooterState lands every ~2s poll, and the
            // "Updated" tick lands in between. Without keys LazyColumn
            // re-measures/re-lays items by position on every such change
            // (the visible flicker/jump); with keys each card keeps its
            // identity and only its content recomposes.
            item(key = "connection") {
                ConnectionCard(viewModel, displayedTelemetry, effectiveNowMillis)
            }
            // No idle ride card: the scooter caches rides driven while the
            // phone is away, so an active local ride is the only state that
            // needs a card (see rideStatusPresentation).
            rideStatusPresentation(
                rideActive = viewModel.rideActive,
                sampleCount = viewModel.rideSampleCount,
                distanceKm = viewModel.rideDistanceKm,
            )?.let { presentation ->
                item(key = "ride") {
                    RideCard(
                        presentation = presentation,
                        onStopRide = { viewModel.stopRide() },
                    )
                }
            }
            if (state == null) {
                item(key = "waiting") {
                    SectionCard("Waiting") {
                        Text(
                            "Waiting for scooter data… Live values appear here as " +
                                "soon as the scooter reports; away from home, relay " +
                                "sync keeps history up to date meanwhile.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                // remember(state): between polls (e.g. a freshness-only
                // recomposition, or the Updated-time text changing) the
                // state instance is unchanged and the row lists are not
                // rebuilt/relaid out; on a new poll they rebuild once.
                item(key = "overview") { OverviewCard(state) }
                item(key = "location") { LocationCard(state) }
                item(key = "battery") {
                    val rows = remember(state) { batteryItems(state) }
                    SectionCard("Battery") { SignalList(rows) }
                }
                item(key = "charging") {
                    val rows = remember(state) { chargingItems(state) }
                    SectionCard("Charging") { SignalList(rows) }
                }
                item(key = "temperatures") {
                    val rows = remember(state) { temperatureItems(state) }
                    SectionCard("Temperatures") { SignalList(rows) }
                }
                item(key = "vehicle") {
                    val rows = remember(state) { vehicleItems(state) }
                    SectionCard("Vehicle") { SignalList(rows) }
                }
                item(key = "link") {
                    val rows = remember(state) { linkItems(state) }
                    SectionCard("Ride link") { SignalList(rows) }
                }
            }
        }
    }
}

@Composable
private fun ConnectionCard(
    viewModel: AppViewModel,
    displayedTelemetry: DisplayedTelemetry,
    nowMillis: Long,
) {
    // The displayed state (LAN poll or live-stream sample) drives the
    // frames/s figure and the telemetry status the pill reads.
    val state = displayedTelemetry.state
    // Counter-free, distinct-until-changed inputs (see
    // AppViewModel.connectionSyncStatus): sync batch counters and
    // attempt-endpoint churn must not recompose this card several times a
    // second, nor alternate the endpoint text it shows.
    val connectionSync by viewModel.connectionSyncStatus.collectAsState()
    val syncStatus = connectionSync.toSyncStatus()
    // Freshness clock: owned by TelemetryScreen, which refreshes it when a
    // poll or a live frame lands and then sleeps in a single delay until
    // the earliest window expiry (LAN grace or live-stream freshness)
    // instead of ticking every second — the old 1s loop was the flicker
    // that lined up with the "Updated:" time changing. A poll failure does
    // not move lastPollAt, so it neither restarts that delay nor flips the
    // label inside the grace window.
    val lastPollAt = viewModel.lastPollAt
    // Pure presentation (SyncStatusPresentation): LAN-live keeps the historic
    // labels (only with a fresh live sample); with no fresh LAN sample a
    // fresh live-stream sample reads "Away · relay live" (source named in
    // the detail); otherwise away from the scooter network the card follows
    // relay sync ("Away · relay syncing" / "… reconnecting") with
    // last-known values, instead of a scary LAN error. The LAN-freshness
    // inputs deliberately still describe the LAN sample, never the
    // live-stream one standing in for it on screen.
    val candidatePresentation = telemetryConnectionPresentation(
        isLanConnected = viewModel.isConnected,
        isAutoConnecting = viewModel.isAutoConnecting,
        lastPollFailed = viewModel.lastPollFailed,
        telemetryStatus = state?.telemetryStatus,
        syncStatus = syncStatus,
        hasConfiguredSession = viewModel.hasConfiguredSession,
        hasScooterSample = viewModel.scooterState != null,
        lastPollAtMillis = lastPollAt,
        nowMillis = nowMillis,
        presentedTransport = connectionSync.presentedTransport,
        hasFreshLiveStream = displayedTelemetry.source == DisplayedTelemetrySource.LIVE_STREAM,
        liveStreamTransportKind = displayedTelemetry.liveTelemetry?.transportKind,
    )
    // Presentation hysteresis (ConnectionPresentationTracker): a candidate
    // that differs from what's on screen is held for
    // CONNECTION_PRESENTATION_HYSTERESIS_MS before it may flip the pill,
    // unless it is terminal (error tone). The freshness clamps remove
    // the known one-frame race at its source; this absorbs any remaining
    // single-frame candidate so it can neither blink the pill nor reach
    // the TelemetryUi log below. The effect re-feeds the candidate after
    // the delay (a changed candidate cancels and restarts it, which also
    // resets the tracker's pending clock); the loop guards clock/handle
    // jitter landing a millisecond shy of the threshold.
    val presentationTracker = remember { ConnectionPresentationTracker() }
    var presentedPresentation by remember {
        mutableStateOf<TelemetryConnectionPresentation?>(null)
    }
    LaunchedEffect(candidatePresentation, nowMillis) {
        presentedPresentation = presentationTracker.update(
            candidatePresentation,
            maxOf(nowMillis, System.currentTimeMillis()),
        )
        while (presentationTracker.pendingCandidate() != null) {
            delay(CONNECTION_PRESENTATION_HYSTERESIS_MS)
            presentedPresentation = presentationTracker.update(
                candidatePresentation,
                System.currentTimeMillis(),
            )
        }
    }
    val presentation = presentedPresentation ?: candidatePresentation
    // Throttled diagnostics: keyed on the *presented* (post-hysteresis)
    // label/tone only, so this fires once per genuine presentation change
    // (plus once on first composition), never per poll/tick/batch or
    // single-frame candidate. Future log exports can prove the pill
    // stopped blinking by counting these lines.
    LaunchedEffect(presentation.label, presentation.tone) {
        AppLog.i(
            TAG_TELEMETRY_UI,
            "connection presentation label=${presentation.label} tone=${presentation.tone}",
        )
    }
    val color = when (presentation.tone) {
        TelemetryConnectionTone.SUCCESS -> Color(0xFF1B8A5A)
        TelemetryConnectionTone.WARNING -> Color(0xFFB26A00)
        TelemetryConnectionTone.INFO -> MaterialTheme.colorScheme.tertiary
        TelemetryConnectionTone.ERROR -> MaterialTheme.colorScheme.error
    }
    // The LAN host wins while a LAN session is active; otherwise name the
    // last *authenticated* sync transport, never the endpoint currently
    // being attempted (which cycles local -> relay under pre-auth failure).
    val endpointText = when {
        viewModel.activeHost.isNotBlank() ->
            "${viewModel.activeHost}:${viewModel.activePort}"
        connectionSync.presentedTransportLabel != null ->
            connectionSync.presentedTransportLabel!!
        else -> ""
    }
    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Fixed minimum height + weighted, ellipsised endpoint text:
            // the pill keeps its size/position and the endpoint can never
            // push it around or reflow the row when its text changes.
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusPill(presentation.label, color)
                if (endpointText.isNotEmpty()) {
                    Text(
                        endpointText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                    )
                }
            }
            presentation.detail?.let { detail ->
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (presentation.tone == TelemetryConnectionTone.ERROR) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            // Always both texts, single-line, tabular digits: the "Updated"
            // time (and frames/s) change on every poll, and neither may
            // change this row's height or move anything else on screen.
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    // Name the displayed source's update time: a live-stream
                    // sample has no LAN poll time, and showing a stale poll
                    // (or "–") beside live values would misdescribe them.
                    // The pill/detail above already says "via relay live".
                    "Updated " + when (displayedTelemetry.source) {
                        DisplayedTelemetrySource.LIVE_STREAM ->
                            displayedTelemetry.liveTelemetry?.receivedAtMillis
                                ?.let(::formatTime) ?: "–"
                        else -> viewModel.lastPollAt?.let(::formatTime) ?: "–"
                    },
                    style = MaterialTheme.typography.bodySmall
                        .copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    state?.framesPerSecond?.let { "$it frames/s" } ?: "–",
                    style = MaterialTheme.typography.bodySmall
                        .copy(fontFeatureSettings = "tnum"),
                    maxLines = 1,
                    textAlign = TextAlign.End,
                )
            }
            // The raw LAN error is shown only for the genuine error tone;
            // while away, transient unreachability is explained by the
            // away detail above instead of a terminal-looking message.
            if (presentation.tone == TelemetryConnectionTone.ERROR) {
                viewModel.connectionError?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

/**
 * Compact status for the local ride currently being recorded (the card only
 * exists while one is active). The same ride state backs the notification,
 * so the screen and the shade can never disagree.
 */
@Composable
private fun RideCard(presentation: RideStatusPresentation, onStopRide: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    presentation.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                TextButton(onClick = onStopRide) { Text("Stop ride") }
            }
            Text(
                presentation.detail,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/**
 * Scooter-reported live location. Coordinates are shown exactly as reported
 * (no platform offset correction). With a fix, an in-app OpenStreetMap
 * (osmdroid) map shows the live marker and accuracy circle above the
 * numeric rows; the button below it still opens an external maps app via
 * a `geo:` intent, falling back to OpenStreetMap in the browser when no
 * app handles `geo:`. The card itself is no longer tap-to-open: a
 * one-finger drag starting on the map scrolls this page (the map is
 * inert to one finger), and only a two-finger gesture pans/pinches the
 * map — see the hint overlaid on it. Recenter (on the map) and
 * Open-in-maps (below) stay ordinary one-tap controls outside that
 * gesture area.
 */
@Composable
private fun LocationCard(state: ScooterState) {
    val context = LocalContext.current
    // Keyed on the fix fields, not the state instance: a fresh ScooterState
    // lands every poll/frame, but the map only needs a new fix object when
    // the reported position/accuracy actually changed (the map view
    // additionally memoises redraws/camera moves on the rounded fix).
    val fix = remember(state.latitude, state.longitude, state.locationAccuracyM) {
        liveLocationFix(state)
    }
    val hasFix = fix != null

    fun openInMaps() {
        val geoUri = ScooterLocationUri.geoUri(state.latitude, state.longitude) ?: return
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(geoUri)))
        } catch (_: ActivityNotFoundException) {
            val osmUri = ScooterLocationUri.openStreetMapUri(state.latitude, state.longitude)
                ?: return
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(osmUri)))
            } catch (_: ActivityNotFoundException) {
                // No maps app and no browser: stay put rather than crash.
            }
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Location",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (!hasFix) {
                Text(
                    "No location fix reported yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                // fix is non-null exactly when hasFix is (see above).
                LiveLocationMap(fix!!, Modifier.fillMaxWidth())
                Text(
                    "Map data © OpenStreetMap contributors",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val rows = remember(state) { locationItems(state) }
                SignalList(rows)
                Button(
                    onClick = { openInMaps() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Open in maps")
                }
            }
        }
    }
}


@Composable
private fun OverviewCard(state: ScooterState) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(Modifier.fillMaxWidth()) {
                MetricTile(
                    label = "Speed",
                    value = state.speedKmh?.let(::wholeNumber) ?: "–",
                    unit = "km/h",
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "Battery",
                    value = state.batteryPercent?.let(::wholeNumber) ?: "–",
                    unit = "%",
                    modifier = Modifier.weight(1f),
                )
            }
            Row(Modifier.fillMaxWidth()) {
                MetricTile(
                    label = "Range",
                    value = state.rangeKm?.let(::oneDecimal) ?: "–",
                    unit = "km",
                    modifier = Modifier.weight(1f),
                )
                MetricTile(
                    label = "Odometer",
                    value = state.odometerKm?.let(::wholeNumber) ?: "–",
                    unit = "km",
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    unit: String,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                value,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.width(4.dp))
            Text(
                unit,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
    }
}

private const val TAG_TELEMETRY_UI = "TelemetryUi"
