package com.s1scope.mobile.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.s1scope.mobile.AppViewModel
import com.s1scope.mobile.data.ScooterLocationUri
import com.s1scope.mobile.data.ScooterState
import kotlinx.coroutines.delay
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TelemetryScreen(
    viewModel: AppViewModel,
    onHistory: () -> Unit,
    onRelay: () -> Unit,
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
                    TextButton(onClick = onHistory) { Text("History") }
                    TextButton(onClick = onRelay) { Text("Relay") }
                    TextButton(onClick = { viewModel.disconnect() }) { Text("Disconnect") }
                },
            )
        },
    ) { padding ->
        val state = viewModel.scooterState
        LazyColumn(
            modifier = Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { ConnectionCard(viewModel) }
            // No idle ride card: the scooter caches rides driven while the
            // phone is away, so an active local ride is the only state that
            // needs a card (see rideStatusPresentation).
            rideStatusPresentation(
                rideActive = viewModel.rideActive,
                sampleCount = viewModel.rideSampleCount,
                distanceKm = viewModel.rideDistanceKm,
            )?.let { presentation ->
                item {
                    RideCard(
                        presentation = presentation,
                        onStopRide = { viewModel.stopRide() },
                    )
                }
            }
            if (state == null) {
                item {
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
                item { OverviewCard(state) }
                item { LocationCard(state) }
                item { SectionCard("Battery") { SignalList(batteryItems(state)) } }
                item { SectionCard("Charging") { SignalList(chargingItems(state)) } }
                item { SectionCard("Temperatures") { SignalList(temperatureItems(state)) } }
                item { SectionCard("Vehicle") { SignalList(vehicleItems(state)) } }
                item { SectionCard("Ride link") { SignalList(linkItems(state)) } }
            }
        }
    }
}

@Composable
private fun ConnectionCard(viewModel: AppViewModel) {
    val state = viewModel.scooterState
    val syncStatus by viewModel.syncStatus.collectAsState()
    // Freshness is evaluated against the clock, so tick (only while a
    // sample could still age out of the freshness window) to let a stale
    // "streaming" label drop to the waiting state even when nothing else
    // recomposes. A new poll restarts the effect with its timestamp.
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    val lastPollAt = viewModel.lastPollAt
    LaunchedEffect(lastPollAt) {
        val polledAt = lastPollAt ?: return@LaunchedEffect
        while (true) {
            nowMillis = System.currentTimeMillis()
            if (nowMillis - polledAt > LIVE_TELEMETRY_MAX_AGE_MS) break
            delay(1_000L)
        }
    }
    // Pure presentation (SyncStatusPresentation): LAN-live keeps the historic
    // labels (only with a fresh live sample); away from the scooter network
    // the card follows relay sync ("Away · relay syncing" / "…
    // reconnecting") with last-known values, instead of a scary LAN error.
    val presentation = telemetryConnectionPresentation(
        isLanConnected = viewModel.isConnected,
        isAutoConnecting = viewModel.isAutoConnecting,
        lastPollFailed = viewModel.lastPollFailed,
        telemetryStatus = state?.telemetryStatus,
        syncStatus = syncStatus,
        hasConfiguredSession = viewModel.hasConfiguredSession,
        hasScooterSample = state != null,
        lastPollAtMillis = lastPollAt,
        nowMillis = nowMillis,
    )
    val color = when (presentation.tone) {
        TelemetryConnectionTone.SUCCESS -> Color(0xFF1B8A5A)
        TelemetryConnectionTone.WARNING -> Color(0xFFB26A00)
        TelemetryConnectionTone.INFO -> MaterialTheme.colorScheme.tertiary
        TelemetryConnectionTone.ERROR -> MaterialTheme.colorScheme.error
    }
    val endpointText = when {
        viewModel.activeHost.isNotBlank() ->
            "${viewModel.activeHost}:${viewModel.activePort}"
        syncStatus.transportLabel != null -> syncStatus.transportLabel!!
        else -> ""
    }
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
                StatusPill(presentation.label, color)
                if (endpointText.isNotEmpty()) {
                    Text(
                        endpointText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "Updated ${viewModel.lastPollAt?.let(::formatTime) ?: "–"}",
                    style = MaterialTheme.typography.bodySmall,
                )
                state?.framesPerSecond?.let {
                    Text("$it frames/s", style = MaterialTheme.typography.bodySmall)
                }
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
 * (no platform offset correction). With a fix, tapping the card or its
 * button opens an external maps app via a `geo:` intent, falling back to
 * OpenStreetMap in the browser when no app handles `geo:`.
 */
@Composable
private fun LocationCard(state: ScooterState) {
    val context = LocalContext.current
    val hasFix = ScooterLocationUri.hasFix(state.latitude, state.longitude)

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
        modifier = Modifier
            .fillMaxWidth()
            .then(if (hasFix) Modifier.clickable { openInMaps() } else Modifier),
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
                SignalList(locationItems(state))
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

private fun locationItems(state: ScooterState): List<Pair<String, String>> = buildList {
    state.latitude?.let { add("Latitude" to ScooterLocationUri.formatCoordinate(it)) }
    state.longitude?.let { add("Longitude" to ScooterLocationUri.formatCoordinate(it)) }
    add(
        "Accuracy" to (state.locationAccuracyM
            ?.let { "%.1f m".format(Locale.US, it) }
            ?: "–"),
    )
    add(
        "Altitude" to (state.locationAltitudeM
            ?.let { "%.1f m".format(Locale.US, it) }
            ?: "–"),
    )
    add("Provider" to (state.locationProvider ?: "–"))
    add(
        "Fix age" to (state.locationFixAgeS
            ?.let { "%.1f s".format(Locale.US, it) }
            ?: "–"),
    )
    state.locationSpeedKmh?.let {
        add("Speed" to "%.1f km/h".format(Locale.US, it))
    }
    state.locationBearingDeg?.let {
        add("Bearing" to "%.0f°".format(Locale.US, it))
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

private fun MutableList<Pair<String, String>>.metric(
    label: String,
    value: Double?,
    suffix: String = "",
    decimals: Int = 1,
) {
    if (value != null) add(label to "%.${decimals}f%s".format(value, suffix))
}

private fun MutableList<Pair<String, String>>.flag(
    label: String,
    value: Boolean?,
    trueText: String = "Yes",
    falseText: String = "No",
) {
    if (value != null) add(label to if (value) trueText else falseText)
}

private fun batteryItems(state: ScooterState): List<Pair<String, String>> =
    buildList {
        metric("State of charge", state.batteryPercent, " %", 1)
        state.batteryPercentSource?.let { add("SoC source" to it) }
        // The BMS does not implement SOH on every model; say so instead of
        // showing a sentinel (or hiding the row and letting it appear to flap).
        val health = state.batteryHealthPercent
            ?.let { "%.1f %%".format(it) }
            ?: "Not reported"
        add("Battery health" to health)
        metric("Pack voltage", state.packVoltage, " V", 1)
        metric("Battery current", state.batteryCurrent, " A", 2)
        metric("Motor current", state.motorCurrent, " A", 2)
        metric("Cell voltage min", state.cellVoltageMinV, " V", 3)
        metric("Cell voltage max", state.cellVoltageMaxV, " V", 3)
        metric("Cell delta", state.cellVoltageDeltaMv, " mV", 0)
        metric("Range eco", state.rangeEcoKm, " km", 1)
        metric("Range sport", state.rangeSportKm, " km", 1)
    }

private fun chargingItems(state: ScooterState): List<Pair<String, String>> =
    buildList {
        flag("Charging", state.charging)
        flag("Charger plugged in", state.chargerPluggedIn)
        metric("Charging power", state.chargingPowerW, " W", 0)
        metric("Charging current", state.chargingCurrentA, " A", 2)
        metric("Charging voltage", state.chargingVoltageV, " V", 1)
        metric("Charging rate", state.chargingRatePercent, " %", 0)
        metric("Time to 80% (slow)", state.chargeTimeTo80SlowMin, " min", 0)
        metric("Time to full (slow)", state.chargeTimeToFullSlowMin, " min", 0)
    }

private fun temperatureItems(state: ScooterState): List<Pair<String, String>> =
    buildList {
        metric("Motor", state.motorTemperatureC, " °C", 1)
        metric("Controller", state.controllerTemperatureC, " °C", 1)
        metric("Pack", state.packTemperatureC, " °C", 1)
        metric("Pack min", state.packTemperatureMinC, " °C", 1)
        metric("Pack max", state.packTemperatureMaxC, " °C", 1)
        metric("PDU", state.pduTemperatureC, " °C", 1)
        metric("Balancing", state.balancingTemperatureC, " °C", 1)
    }

private fun vehicleItems(state: ScooterState): List<Pair<String, String>> =
    buildList {
        flag("Locked", state.locked)
        flag("Side stand", state.sideStandUp, trueText = "Up", falseText = "Down")
        flag("Front brake", state.frontBrakePressed, trueText = "Pressed", falseText = "Released")
        flag("Rear brake", state.rearBrakePressed, trueText = "Pressed", falseText = "Released")
        state.vehicleState?.let { add("Vehicle state" to it) }
        add("Faults" to if (state.faults.isEmpty()) "None" else state.faults.joinToString(", "))
    }

private fun linkItems(state: ScooterState): List<Pair<String, String>> =
    buildList {
        state.host?.let { add("Reported host" to it) }
        state.framesPerSecond?.let { add("Frames/s" to it.toString()) }
        state.canPacketsTotal?.let { add("CAN packets" to it.toString()) }
        state.decodedFramesTotal?.let { add("Decoded frames" to it.toString()) }
        state.lastRawFrameId?.let { add("Last frame id" to it) }
        state.lastVehicleFrameAt?.let { add("Last vehicle frame" to it) }
        state.appVersion?.let { version ->
            add("Service version" to (state.buildNumber?.let { "$version ($it)" } ?: version))
        }
        state.updatedAt?.let { add("Scooter updated at" to it) }
    }
