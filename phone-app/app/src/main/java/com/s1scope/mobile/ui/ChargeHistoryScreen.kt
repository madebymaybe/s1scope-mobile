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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.s1scope.mobile.AppViewModel
import com.s1scope.mobile.data.ChargeSession
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Charge history: charging sessions derived from the synced telemetry
 * stream, with energy, SoC gain, temperature swing and duration.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChargeHistoryScreen(viewModel: AppViewModel, onBack: () -> Unit) {
    LaunchedEffect(Unit) { viewModel.loadChargeSessions() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Charging history") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        },
    ) { padding ->
        val sessions = viewModel.chargeSessions
        when {
            viewModel.chargeSessionsLoading && sessions.isEmpty() -> Box(
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }

            sessions.isEmpty() -> Box(
                modifier = Modifier.padding(padding).fillMaxSize().padding(32.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "No charging sessions recorded yet.\n" +
                        "Charge the scooter while it is connected to record one.",
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            else -> LazyColumn(
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(sessions, key = { "${it.startedAtMs}-${it.endedAtMs}" }) { session ->
                    ChargeSessionCard(session)
                }
            }
        }
    }
}

@Composable
private fun ChargeSessionCard(session: ChargeSession) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "${formatChargeTime(session.startedAtMs)} → ${formatChargeTime(session.endedAtMs)}",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "${formatChargeDuration(session.durationMs)} · ${session.sampleCount} samples",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ChargeStatRow(
                "Energy",
                session.energyWh?.let { String.format(Locale.US, "%.2f kWh", it / 1000.0) } ?: "–",
            )
            ChargeStatRow("Battery", batteryText(session))
            ChargeStatRow("Temperature", temperatureText(session))
        }
    }
}

@Composable
private fun ChargeStatRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}

private fun batteryText(session: ChargeSession): String {
    val start = session.startBatteryPercent
    val end = session.endBatteryPercent
    if (start == null || end == null) return "–"
    val delta = session.deltaSocPercent ?: 0.0
    return String.format(Locale.US, "%.0f%% → %.0f%% (%+.0f%%)", start, end, delta)
}

private fun temperatureText(session: ChargeSession): String {
    val min = session.temperatureMinC ?: return "–"
    val max = session.temperatureMaxC ?: return "–"
    val swing = session.temperatureSwingC ?: 0.0
    return String.format(Locale.US, "%.0f–%.0f °C (swing %.1f)", min, max, swing)
}

private fun formatChargeTime(ms: Long): String =
    DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.getDefault())
        .format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

private fun formatChargeDuration(ms: Long): String {
    val minutes = (ms / 60_000L).coerceAtLeast(0L)
    return if (minutes < 60) {
        "$minutes min"
    } else {
        String.format(Locale.US, "%dh %02dm", minutes / 60, minutes % 60)
    }
}
