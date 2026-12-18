package com.s1scope.mobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.s1scope.mobile.AppViewModel
import com.s1scope.mobile.data.BatteryHealthEstimate
import com.s1scope.mobile.data.EfficiencyHint
import com.s1scope.mobile.data.RideSample
import com.s1scope.mobile.data.RideSummary
import com.s1scope.mobile.data.RideSummaryStats
import com.s1scope.mobile.data.RideTrail
import com.s1scope.mobile.data.sync.SyncGap
import java.time.LocalDate
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenCharging: () -> Unit,
    onOpenRide: (RideSummary) -> Unit,
    onOpenSynced: (SyncedHistoryEntry) -> Unit,
) {
    LaunchedEffect(Unit) { viewModel.loadHistory() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Ride history") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            HistoryQuickActions(onOpenCharging = onOpenCharging)
            when {
                viewModel.historyLoading &&
                    viewModel.rideSummaries.isEmpty() &&
                    viewModel.syncedSummaries.isEmpty() -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }

                viewModel.rideSummaries.isEmpty() && viewModel.syncedSummaries.isEmpty() -> Box(
                    modifier = Modifier.fillMaxSize().padding(32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        // The estimate card stays reachable (with its honest
                        // empty state) even before any ride/sync exists.
                        EstimatedBatteryHealthCard(
                            estimates = viewModel.batteryHealthEstimates,
                            nominalPackCapacityWh = viewModel.packCapacityWh,
                        )
                        Spacer(Modifier.height(16.dp))
                        Text(
                            "No rides recorded yet.\nConnect to the scooter to start one.",
                            textAlign = TextAlign.Center,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                else -> HistoryList(viewModel, PaddingValues(0.dp), onOpenRide, onOpenSynced)
            }
        }
    }
}

/** Both sources in one list: synced aggregates first, then rides grouped by day. */
@Composable
private fun HistoryList(
    viewModel: AppViewModel,
    padding: PaddingValues,
    onOpenRide: (RideSummary) -> Unit,
    onOpenSynced: (SyncedHistoryEntry) -> Unit,
) {
    val syncedEntries = HistoryGrouping.syncedWithGaps(viewModel.syncedSummaries, viewModel.syncGaps)
    val dayGroups = HistoryGrouping.groupRidesByDay(viewModel.rideSummaries)
    val today = LocalDate.now()

    LazyColumn(
        modifier = Modifier.padding(padding).fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Estimated capacity/SOH from coulomb counting, at the top of
        // history. Labelled as estimated from charge data so it is never
        // confused with the BMS "Battery health" telemetry row.
        item(key = "battery-health-estimate") {
            EstimatedBatteryHealthCard(
                estimates = viewModel.batteryHealthEstimates,
                nominalPackCapacityWh = viewModel.packCapacityWh,
            )
        }

        item { SectionTitle("Synced history") }
        if (syncedEntries.isEmpty()) {
            item { EmptyHint("Nothing synced yet.") }
        } else {
            items(syncedEntries, key = { "sync-${it.summary.scooterIdHex}" }) { entry ->
                SyncedCard(entry, onClick = { onOpenSynced(entry) })
            }
            if (syncedEntries.any { it.gaps.isNotEmpty() }) {
                item {
                    Text(
                        "Gap markers are advisory relay notices; they never assert that data was lost.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item { Spacer(Modifier.height(8.dp)) }

        item { SectionTitle("Rides recorded on this phone") }
        if (dayGroups.isEmpty()) {
            item { EmptyHint("No rides recorded on this phone yet.") }
        } else {
            for (group in dayGroups) {
                item(key = "day-${group.date}") {
                    DayHeader(HistoryGrouping.dayLabel(group.date, today))
                }
                items(group.rides, key = { it.id }) { ride ->
                    RideCard(ride, onClick = { onOpenRide(ride) })
                }
            }
        }
    }
}

/**
 * "Estimated battery health": capacity/SOH counted from charge/discharge
 * sessions in the synced stream. Always labelled as estimated from charge
 * data and kept distinct from the BMS-reported "Battery health" row on the
 * telemetry screen, which this neither replaces nor duplicates.
 */
@Composable
internal fun EstimatedBatteryHealthCard(
    estimates: List<BatteryHealthEstimate>,
    nominalPackCapacityWh: Double?,
) {
    val presentation = remember(estimates, nominalPackCapacityWh) {
        estimatedBatteryHealth(estimates, nominalPackCapacityWh)
    }
    val latest = presentation.latest
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Estimated battery health",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Estimated from charge data by counting charge in and out " +
                        "of the pack. This is not the \u201CBMS reported SoH\u201D reading.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (latest == null) {
                Text(
                    "Not enough charge data yet \u2014 a charge or discharge session " +
                        "with at least a 20% battery swing over about 10 minutes " +
                        "of samples is needed before a capacity can be estimated.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SummaryMetric(
                        "Estimated capacity",
                        formatEstimatedCapacityWh(latest),
                        Modifier.weight(1f),
                    )
                    presentation.sohPercent?.let { soh ->
                        SummaryMetric(
                            "State of health",
                            "%.1f %%".format(Locale.US, soh),
                            Modifier.weight(1f),
                        )
                    }
                }
                if (latest.estimatedCapacityWh != null) {
                    Text(
                        "Capacity ${formatEstimatedCapacityAh(latest)}" +
                            presentation.sohPercent?.let { soh ->
                                " \u00B7 SOH %.1f%% of your %.0f Wh pack".format(
                                    Locale.US,
                                    soh,
                                    presentation.nominalPackCapacityWh ?: 0.0,
                                )
                            }.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (presentation.sohPercent == null) {
                    Text(
                        "Set your pack capacity in Connection \u2192 Ride efficiency " +
                            "to show SOH % against it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    estimateDetailsLine(latest),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    estimateThroughputLine(latest),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (presentation.recent.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "Recent estimates",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        for (estimate in presentation.recent) {
                            Text(
                                estimateRecentLine(estimate),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** "Charge · 20 Dec 2026, 01:05 · 2h 05m · ΔSoC +62% · GOOD · avg 28.5 °C". */
internal fun estimateDetailsLine(estimate: BatteryHealthEstimate): String =
    listOfNotNull(
        batterySessionLabel(estimate.sessionType),
        formatDateTime(estimate.endedAtMs),
        formatDurationMs(estimate.endedAtMs - estimate.startedAtMs),
        "ΔSoC ${formatDeltaSoc(estimate)}",
        "${estimate.quality.name} quality",
        estimate.averageTemperatureC?.let { "avg %.1f °C".format(Locale.US, it) },
    ).joinToString(" · ")

/** "Counted 12.3 Ah · 660 Wh over 125 samples". */
internal fun estimateThroughputLine(estimate: BatteryHealthEstimate): String =
    listOfNotNull(
        "Counted %.1f Ah".format(Locale.US, estimate.throughputAh),
        estimate.throughputWh?.let { "%.0f Wh".format(Locale.US, it) },
        "${estimate.sampleCount} samples",
    ).joinToString(" · ")

/** One compact row of the recent-estimates list. */
internal fun estimateRecentLine(estimate: BatteryHealthEstimate): String =
    listOfNotNull(
        formatDateTime(estimate.endedAtMs),
        batterySessionLabel(estimate.sessionType),
        formatEstimatedCapacityWh(estimate),
        "ΔSoC ${formatDeltaSoc(estimate)}",
        estimate.quality.name,
    ).joinToString(" · ")

@Composable
private fun HistoryQuickActions(onOpenCharging: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = onOpenCharging,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp),
        ) {
            Text("Charging history", style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
        LogMenu(modifier = Modifier.weight(1f))
    }
}

@Composable
private fun LogMenu(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        TextButton(
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 6.dp),
        ) {
            Text("Logs", style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("Export logs") },
                onClick = {
                    expanded = false
                    shareLogs(context)
                },
            )
            DropdownMenuItem(
                text = { Text("Clear logs") },
                onClick = {
                    expanded = false
                    clearLogs(context)
                },
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun DayHeader(label: String) {
    Text(
        label,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun EmptyHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun RideCard(ride: RideSummary, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    formatDateTime(ride.startedAt),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    ride.stats?.let { formatDurationMs(it.durationMs) }
                        ?: formatDuration(ride.startedAt, ride.endedAt),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                rideEssentials(ride),
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                rideSecondary(ride),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SyncedCard(entry: SyncedHistoryEntry, onClick: () -> Unit) {
    val summary = entry.summary
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "Scooter ${summary.scooterIdHex.take(8)}…",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "${summary.recordCount} samples",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "Sequences ${summary.firstSequence}–${summary.lastSequence}",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                listOfNotNull(
                    HistoryGrouping.syncedSpan(summary)?.let { formatDurationMs(it) },
                    HistoryGrouping.syncedLatest(summary)
                        ?.let { "latest ${formatDateTime(it)}" }
                        ?: "time not recorded",
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (entry.gaps.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Recorded gaps",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                for (gap in entry.gaps) GapMarker(gap)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Open rides and samples ›",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
internal fun GapMarker(gap: SyncGap) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    ) {
        Text(
            "Gap ${gap.firstSequence}–${gap.lastSequence} · ${gap.reason}",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
        )
    }
}

/** Distance with more precision when it is short, so 0.4 km does not read as 0.4. */
internal fun formatDistanceKm(km: Double): String =
    if (km < 10.0) "%.2f km".format(km) else "%.1f km".format(km)

/** "%/km" always when available, "Wh/km" only with a configured capacity. */
internal fun formatEfficiency(stats: RideSummaryStats?): String {
    if (stats == null) return "–"
    val parts = buildList {
        stats.percentPerKm?.let { add("%.2f %%/km".format(it)) }
        stats.whPerKm?.let { add("%.1f Wh/km".format(it)) }
    }
    if (parts.isNotEmpty()) return parts.joinToString(" · ")
    // No bare "-": say why efficiency cannot be derived from this ride.
    return when (stats.efficiencyHint()) {
        EfficiencyHint.BATTERY_NOT_REPORTED -> "Battery level not reported"
        EfficiencyHint.NO_DISTANCE -> "Distance too short for efficiency"
        EfficiencyHint.BATTERY_UNCHANGED -> "Battery unchanged during ride"
        EfficiencyHint.BATTERY_CHARGED -> "Battery charged during ride"
        // Capacity only affects Wh/km, and %/km would already be shown above.
        EfficiencyHint.CAPACITY_NOT_SET, null -> "–"
    }
}

/** "avg 57.8 V · 58.2 → 56.1 V · drop 2.1 V"; voltage needs no capacity. */
internal fun formatPackVoltage(stats: RideSummaryStats, average: Double): String {
    val parts = buildList {
        add("avg %.1f V".format(average))
        val start = stats.packVoltageStart
        val end = stats.packVoltageEnd
        if (start != null && end != null && start != end) {
            add("%.1f → %.1f V".format(start, end))
        }
        stats.packVoltageDrop?.takeIf { it > VOLTAGE_DROP_EPS }?.let {
            add("drop %.1f V".format(it))
        }
    }
    return parts.joinToString(" · ")
}

/** Below this a start/end difference is just measurement noise. */
private const val VOLTAGE_DROP_EPS = 0.05

/** "82% → 64% (-18%)"; the signed part is the net change, so a charge is "+". */
internal fun formatBattery(stats: RideSummaryStats?): String? {
    if (stats == null) return null
    val start = stats.batteryStartPercent ?: return null
    val end = stats.batteryEndPercent ?: return null
    val delta = stats.batteryDeltaPercent
    return if (delta != null && delta != 0.0) {
        "%.0f%% → %.0f%% (%+.0f%%)".format(start, end, -delta)
    } else {
        "%.0f%% → %.0f%%".format(start, end)
    }
}

/** Pre-stats fallback for rows that only carry the SQL projection. */
private fun legacyRideStats(ride: RideSummary): String {
    val parts = buildList {
        ride.odometerDeltaKm?.let { add("%.1f km".format(it)) }
        ride.maxSpeedKmh?.let { add("max %.0f km/h".format(it)) }
        if (ride.minBatteryPercent != null && ride.maxBatteryPercent != null) {
            add("%.0f%% → %.0f%%".format(ride.maxBatteryPercent, ride.minBatteryPercent))
        }
    }
    return if (parts.isEmpty()) "No samples" else parts.joinToString(" · ")
}

/** The essentials of a ride row: distance, average speed, efficiency. */
private fun rideEssentials(ride: RideSummary): String {
    val stats = ride.stats ?: return legacyRideStats(ride)
    val parts = buildList {
        add(formatDistanceKm(stats.distanceKm))
        stats.averageSpeedKmh?.let { add("avg %.1f km/h".format(it)) }
        add(formatEfficiency(stats))
    }
    return parts.joinToString(" · ")
}

/** Battery, host and sample count: still available, but secondary. */
private fun rideSecondary(ride: RideSummary): String =
    listOfNotNull(formatBattery(ride.stats), ride.host, "${ride.sampleCount} samples")
        .joinToString(" · ")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RideDetailScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Ride details") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        },
    ) { padding ->
        val ride = viewModel.selectedRide
        if (ride == null) {
            Box(
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Ride not available")
                    TextButton(onClick = onBack) { Text("Back to history") }
                }
            }
        } else {
            // The raw samples stay available but secondary: collapsed until
            // the user asks for them.
            var samplesExpanded by rememberSaveable(ride.id) { mutableStateOf(false) }
            // The travelled path, in recorded order. Empty for rides
            // recorded before coordinates were stored (or with no fix):
            // those show no map, only the one-line note below.
            val trailPoints = remember(viewModel.selectedRideSamples) {
                RideTrail.fromRideSamples(viewModel.selectedRideSamples)
            }
            LazyColumn(
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item { RideSummaryCard(ride, viewModel.selectedRideStats) }
                if (trailPoints.isNotEmpty()) {
                    item(key = "trail-${ride.id}") {
                        Card(Modifier.fillMaxWidth()) {
                            Box(Modifier.padding(16.dp)) {
                                RideTrailSection(trailPoints, Modifier.fillMaxWidth())
                            }
                        }
                    }
                } else if (!viewModel.rideDetailLoading && viewModel.selectedRideSamples.isNotEmpty()) {
                    item(key = "trail-none-${ride.id}") {
                        Text(
                            "No location recorded for this ride.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                item {
                    SamplesToggle(
                        count = viewModel.selectedRideSamples.size,
                        expanded = samplesExpanded,
                        onToggle = { samplesExpanded = !samplesExpanded },
                    )
                }
                if (samplesExpanded) {
                    if (viewModel.rideDetailLoading) {
                        item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    } else if (viewModel.selectedRideSamples.isEmpty()) {
                        item {
                            Text(
                                "No samples recorded for this ride.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        item { SampleHeader() }
                        items(viewModel.selectedRideSamples) { sample -> SampleRow(sample) }
                    }
                }
            }
        }
    }
}

/** The prominent part of the detail screen: what the ride amounted to. */
@Composable
private fun RideSummaryCard(ride: RideSummary, stats: RideSummaryStats?) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    formatDateTime(ride.startedAt),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "${ride.host} · ${stats?.sampleCount ?: ride.sampleCount} samples",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (stats == null) {
                Text(legacyRideStats(ride), style = MaterialTheme.typography.bodyMedium)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SummaryMetric("Duration", formatDurationMs(stats.durationMs), Modifier.weight(1f))
                    SummaryMetric("Distance", formatDistanceKm(stats.distanceKm), Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SummaryMetric(
                        "Average speed",
                        stats.averageSpeedKmh?.let { "%.1f km/h".format(it) } ?: "–",
                        Modifier.weight(1f),
                    )
                    SummaryMetric(
                        "Max speed",
                        stats.maxSpeedKmh?.let { "%.0f km/h".format(it) } ?: "–",
                        Modifier.weight(1f),
                    )
                }
                SummaryMetric("Battery", formatBattery(stats) ?: "–")
                SummaryMetric("Efficiency", formatEfficiency(stats))
                stats.averagePackVoltage?.let { average ->
                    SummaryMetric("Pack voltage", formatPackVoltage(stats, average))
                }
                when (stats.efficiencyHint()) {
                    EfficiencyHint.CAPACITY_NOT_SET -> Text(
                        "Set battery capacity for Wh/km (Connect → Ride efficiency).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    EfficiencyHint.BATTERY_NOT_REPORTED -> Text(
                        "No battery percentage was reported during this ride.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    else -> Unit
                }
            }
            ride.endReason?.let { reason ->
                Text(
                    "Ended: $reason",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun SummaryMetric(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
internal fun SamplesToggle(count: Int, expanded: Boolean, onToggle: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Samples ($count)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
            )
            Text(
                if (expanded) "Hide" else "Show",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
internal fun SampleHeader() {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HeaderText("Time", Modifier.width(72.dp))
        HeaderText("Speed", Modifier.weight(1f))
        HeaderText("Battery", Modifier.width(52.dp), TextAlign.End)
        HeaderText("Pack", Modifier.width(64.dp), TextAlign.End)
    }
}

@Composable
private fun HeaderText(text: String, modifier: Modifier = Modifier, align: TextAlign = TextAlign.Start) {
    Text(
        text,
        modifier = modifier,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = align,
    )
}

@Composable
internal fun SampleRow(sample: RideSample) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            formatTime(sample.recordedAt),
            modifier = Modifier.width(72.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            sample.speedKmh?.let { "%.1f km/h".format(it) } ?: "–",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            sample.batteryPercent?.let { "%.0f%%".format(it) } ?: "–",
            modifier = Modifier.width(52.dp),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.End,
        )
        Text(
            sample.packVoltage?.let { "%.1f V".format(it) } ?: "",
            modifier = Modifier.width(64.dp),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.End,
        )
    }
}
