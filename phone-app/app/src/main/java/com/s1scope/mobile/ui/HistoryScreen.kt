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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.s1scope.mobile.AppViewModel
import com.s1scope.mobile.data.RideSample
import com.s1scope.mobile.data.RideSummary
import com.s1scope.mobile.data.sync.SyncGap
import com.s1scope.mobile.data.sync.SyncedSummary
import java.time.LocalDate

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenRide: (RideSummary) -> Unit,
) {
    LaunchedEffect(Unit) { viewModel.loadHistory() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Ride history") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
                actions = { LogMenu() },
            )
        },
    ) { padding ->
        when {
            viewModel.historyLoading &&
                viewModel.rideSummaries.isEmpty() &&
                viewModel.syncedSummaries.isEmpty() -> Box(
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }

            viewModel.rideSummaries.isEmpty() && viewModel.syncedSummaries.isEmpty() -> Box(
                modifier = Modifier.padding(padding).fillMaxSize().padding(32.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "No rides recorded yet.\nConnect to the scooter to start one.",
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            else -> HistoryList(viewModel, padding, onOpenRide)
        }
    }
}

/** Both sources in one list: synced aggregates first, then rides grouped by day. */
@Composable
private fun HistoryList(
    viewModel: AppViewModel,
    padding: PaddingValues,
    onOpenRide: (RideSummary) -> Unit,
) {
    val syncedEntries = HistoryGrouping.syncedWithGaps(viewModel.syncedSummaries, viewModel.syncGaps)
    val dayGroups = HistoryGrouping.groupRidesByDay(viewModel.rideSummaries)
    val today = LocalDate.now()

    LazyColumn(
        modifier = Modifier.padding(padding).fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { SectionTitle("Synced from relay") }
        if (syncedEntries.isEmpty()) {
            item { EmptyHint("Nothing synced from the relay yet.") }
        } else {
            items(syncedEntries, key = { "sync-${it.summary.scooterIdHex}" }) { entry ->
                SyncedCard(entry)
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

@Composable
private fun LogMenu() {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }) { Text("Logs") }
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
                    formatDuration(ride.startedAt, ride.endedAt),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                rideStats(ride),
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "${ride.host} · ${ride.sampleCount} samples",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SyncedCard(entry: SyncedHistoryEntry) {
    val summary = entry.summary
    Card(Modifier.fillMaxWidth()) {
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
                syncedSpan(summary)?.let { "$it · latest ${formatDateTime(summary.latestWallClockMillis)}" }
                    ?: "Latest ${formatDateTime(summary.latestWallClockMillis)}",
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
        }
    }
}

/** Time between the oldest and newest synced record, or null for a single one. */
private fun syncedSpan(summary: SyncedSummary): String? =
    if (summary.latestWallClockMillis > summary.earliestWallClockMillis) {
        formatDuration(summary.earliestWallClockMillis, summary.latestWallClockMillis)
    } else {
        null
    }

@Composable
private fun GapMarker(gap: SyncGap) {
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

private fun rideStats(ride: RideSummary): String {
    val parts = buildList {
        ride.odometerDeltaKm?.let { add("%.1f km".format(it)) }
        ride.maxSpeedKmh?.let { add("max %.0f km/h".format(it)) }
        if (ride.minBatteryPercent != null && ride.maxBatteryPercent != null) {
            add("%.0f%% → %.0f%%".format(ride.maxBatteryPercent, ride.minBatteryPercent))
        }
    }
    return if (parts.isEmpty()) "No samples" else parts.joinToString(" · ")
}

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
            LazyColumn(
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item { RideSummaryBlock(ride) }
                item { SampleHeader() }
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
                    items(viewModel.selectedRideSamples) { sample -> SampleRow(sample) }
                }
            }
        }
    }
}

@Composable
private fun RideSummaryBlock(ride: RideSummary) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                formatDateTime(ride.startedAt),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "${formatDuration(ride.startedAt, ride.endedAt)} · ${ride.sampleCount} samples",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(rideStats(ride), style = MaterialTheme.typography.bodyMedium)
            ride.endReason?.let { reason ->
                Text(
                    "Ended: $reason",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                ride.host,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SampleHeader() {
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
private fun SampleRow(sample: RideSample) {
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
