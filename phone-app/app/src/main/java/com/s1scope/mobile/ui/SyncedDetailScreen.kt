package com.s1scope.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.s1scope.mobile.AppViewModel
import com.s1scope.mobile.data.EfficiencyHint
import com.s1scope.mobile.data.RideTrail
import com.s1scope.mobile.data.sync.SyncedRideGroup
import com.s1scope.mobile.data.sync.SyncedSegmentationConfig
import java.time.LocalDate

/**
 * Detail of one scooter's synced backlog: the same record stream the relay
 * delivered, segmented into ride-like groups and summarised with the local
 * ride detail's [com.s1scope.mobile.data.RideSummaryAccumulator].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncedDetailScreen(viewModel: AppViewModel, onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Synced rides") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        },
    ) { padding ->
        val summary = viewModel.selectedSyncedSummary
        if (summary == null) {
            Box(
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Synced history not available")
                    TextButton(onClick = onBack) { Text("Back to history") }
                }
            }
            return@Scaffold
        }

        // Only the expanded groups render their sample rows; large groups keep
        // a capped preview, so this never inflates the whole backlog.
        var expandedGroups by remember(summary.scooterIdHex) { mutableStateOf(emptySet<Int>()) }

        LazyColumn(
            modifier = Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { SyncedDetailHeader(viewModel) }
            if (viewModel.syncedDetailLoading) {
                item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            }

            val groups = viewModel.syncedGroups
            if (!viewModel.syncedDetailLoading && groups.isEmpty()) {
                item {
                    Text(
                        if (viewModel.syncedDetailLoadedRecords > 0) {
                            "No rides in these synced records: none of them show motion. " +
                                "Parked records on their own are not shown as rides."
                        } else {
                            "No synced records to show for this scooter."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Newest ride first. The segmenter still produces groups (and
            // their indexes) chronologically; only the display order is
            // reversed, so gap markers stay attached to the same group:
            // the trailing gaps (after the newest record) lead the list,
            // and each group's preceding gaps follow its card below it.
            if (viewModel.syncedTrailingGaps.isNotEmpty()) {
                item(key = "trailing-gaps") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "After the last record",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        for (gap in viewModel.syncedTrailingGaps) GapMarker(gap)
                    }
                }
            }

            for (group in groups.asReversed()) {
                val expanded = group.index in expandedGroups
                item(key = "group-${group.index}") {
                    SyncedGroupCard(
                        group = group,
                        expanded = expanded,
                        onToggleSamples = {
                            expandedGroups = if (expanded) {
                                expandedGroups - group.index
                            } else {
                                expandedGroups + group.index
                            }
                        },
                    )
                }
                if (expanded) {
                    item(key = "sample-header-${group.index}") { SampleHeader() }
                    items(
                        group.previewSamples,
                        key = { "sample-${group.index}-${it.sequence}" },
                    ) { sample -> SampleRow(sample.toRideSample()) }
                    if (group.previewTruncated) {
                        item(key = "sample-more-${group.index}") {
                            Text(
                                "Showing ${group.previewSamples.size} of ${group.sampleCount} " +
                                    "samples; the summary above covers all of them.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                if (group.precedingGaps.isNotEmpty()) {
                    item(key = "gaps-${group.index}") {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (gap in group.precedingGaps) GapMarker(gap)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SyncedDetailHeader(viewModel: AppViewModel) {
    val summary = viewModel.selectedSyncedSummary ?: return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "Scooter ${summary.scooterIdHex.take(8)}…",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "${summary.recordCount} records · sequences " +
                    "${summary.firstSequence}–${summary.lastSequence}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                if (viewModel.syncedDetailLoading) {
                    "Reading synced records…"
                } else {
                    "Grouped into ${viewModel.syncedGroups.size} rides by sequence continuity, " +
                        "the ${SyncedSegmentationConfig().idleTimeoutMs / 1000}s " +
                        "idle window and relay gap notices. A ride runs from its first to " +
                        "its last moving record; parked records before or after it are excluded."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (viewModel.syncedDetailTruncated) {
                Text(
                    "Showing the most recent ${viewModel.syncedDetailLoadedRecords} of " +
                        "${viewModel.syncedDetailTotalRecords} records; older records are " +
                        "not loaded.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                "Distance, average speed and efficiency come from the odometer in the synced " +
                    "payload. Records stored before this app version decoded it have none and " +
                    "show –; their speed, battery and voltage are still summarised.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SyncedGroupCard(
    group: SyncedRideGroup,
    expanded: Boolean,
    onToggleSamples: () -> Unit,
) {
    val stats = group.stats
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    // A backlog can be days old: the date is always shown and
                    // recent days add "2 days ago" so old data is not mistaken
                    // for a live ride.
                    HistoryGrouping.syncedGroupTimeLabel(group.startedAt, LocalDate.now()),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    if (group.startedAt == null) "–" else formatDurationMs(stats.durationMs),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "Sequences ${group.firstSequence}–${group.lastSequence} · " +
                    "${group.sampleCount} samples" +
                    if (group.untimedSampleCount > 0) {
                        " · ${group.untimedSampleCount} without time"
                    } else {
                        ""
                    } +
                    if (group.movingSampleCount == 0) " · no motion" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SummaryMetric(
                    "Duration",
                    if (group.startedAt == null) "–" else formatDurationMs(stats.durationMs),
                    Modifier.weight(1f),
                )
                SummaryMetric(
                    "Distance",
                    if (stats.distanceKm > 0.0) formatDistanceKm(stats.distanceKm) else "–",
                    Modifier.weight(1f),
                )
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
            SummaryMetric(
                "Efficiency",
                if (stats.distanceKm > 0.0) formatEfficiency(stats) else "–",
            )
            stats.averagePackVoltage?.let { average ->
                SummaryMetric("Pack voltage", formatPackVoltage(stats, average))
            }

            if (stats.distanceKm > 0.0) {
                when (stats.efficiencyHint()) {
                    EfficiencyHint.CAPACITY_NOT_SET -> HintText(
                        "Set battery capacity for Wh/km (Connect → Ride efficiency).",
                    )
                    EfficiencyHint.BATTERY_NOT_REPORTED -> HintText(
                        "No battery percentage was reported during this ride.",
                    )
                    else -> Unit
                }
            } else {
                HintText(
                    "No odometer travel in these records: distance, average speed and " +
                        "efficiency unavailable.",
                )
            }

            if (group.untimedSampleCount > 0) {
                HintText(
                    "${group.untimedSampleCount} records have no usable timestamp " +
                        "(scooter clock not set); they are kept but do not count towards " +
                        "the duration.",
                )
            }

            // The travelled path over this group's trimmed records. The
            // segmenter-collected trail is authoritative (the preview is
            // capped, so deriving from it could truncate the ride); the
            // preview extraction is only a fallback for a group built
            // without one. No trail (records stored before coordinates
            // were decoded, or no fix) shows no map and leaves the summary
            // exactly as it was.
            val trailPoints = if (group.trailPoints.isNotEmpty()) {
                group.trailPoints
            } else {
                RideTrail.extract(group.previewSamples, { it.latitudeDeg }, { it.longitudeDeg })
            }
            if (trailPoints.isNotEmpty()) {
                RideTrailSection(trailPoints, Modifier.fillMaxWidth())
            }

            SamplesToggle(
                count = group.sampleCount,
                expanded = expanded,
                onToggle = onToggleSamples,
            )
        }
    }
}

@Composable
private fun HintText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
