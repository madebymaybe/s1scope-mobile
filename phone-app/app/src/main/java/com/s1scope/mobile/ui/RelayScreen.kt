package com.s1scope.mobile.ui

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.s1scope.mobile.AppViewModel
import com.s1scope.mobile.data.sync.DeveloperRelay
import com.s1scope.mobile.data.sync.SyncPhase
import com.s1scope.mobile.data.sync.SyncStatus
import com.s1scope.mobile.data.sync.SyncedSummary
import com.s1scope.mobile.ui.theme.NightDash
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Relay settings and sync status. Records arrive over the outbound
 * `PhoneRelay.Connect` stream from whichever endpoint selection picked: the
 * scooter's local sync server when reachable (preferred), otherwise the relay
 * configured here. The phone never listens for either endpoint.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RelayScreen(viewModel: AppViewModel, onBack: () -> Unit) {
    val status by viewModel.syncStatus.collectAsState()
    LaunchedEffect(Unit) { viewModel.loadSyncHistory() }

    // Ticks only while a retry is scheduled so the countdown stays live.
    val retryAt = status.retryAtMillis
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(retryAt) {
        if (retryAt == null) return@LaunchedEffect
        while (true) {
            nowMillis = System.currentTimeMillis()
            if (nowMillis >= retryAt) break
            delay(COUNTDOWN_TICK_MS)
        }
    }

    var showAdvanced by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Connection settings") },
                navigationIcon = { TextButton(onClick = onBack) { Text("Back") } },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            RelayHeaderCard(status, nowMillis)

            SectionCard("Developer relay") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = viewModel::connectToDeveloperRelay,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Connect to developer's relay")
                    }
                    Text(
                        "Configures ${DeveloperRelay.HOST}:${DeveloperRelay.PORT} with TLS and " +
                            "authenticated device streams. Payload-level end-to-end encryption " +
                            "is not implemented yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SectionCard("Connection") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = viewModel.relayHostInput,
                        onValueChange = { viewModel.relayHostInput = it },
                        label = { Text("Relay host") },
                        placeholder = { Text("127.0.0.1") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = viewModel.relayPortInput,
                        onValueChange = { viewModel.relayPortInput = it.filter(Char::isDigit).take(5) },
                        label = { Text("Port") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    ToggleRow(
                        label = "TLS transport",
                        checked = viewModel.relayTls,
                        onCheckedChange = { viewModel.relayTls = it },
                    )
                    ToggleRow(
                        label = "Prefer local scooter sync",
                        checked = viewModel.preferLocalSync,
                        onCheckedChange = { viewModel.preferLocalSync = it },
                    )
                    Text(
                        "Uses the saved scooter LAN connection first (port 50052) and falls " +
                            "back to the relay when the scooter is not reachable.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ToggleRow(
                        label = "Enable relay sync (fallback)",
                        checked = viewModel.relayEnabled,
                        onCheckedChange = { viewModel.relayEnabled = it },
                    )
                    Text(
                        "The relay is the remote fallback. Local sync still runs when this " +
                            "is off, as long as a scooter connection is saved.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    viewModel.relaySettingsError?.let { message ->
                        CalloutBanner(message, MaterialTheme.colorScheme.error)
                    }
                    Button(
                        onClick = viewModel::saveRelaySettings,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (viewModel.relayEnabled || viewModel.preferLocalSync) {
                                "Save & connect"
                            } else {
                                "Save"
                            }
                        )
                    }
                    TextButton(onClick = { showAdvanced = !showAdvanced }) {
                        Text(
                            if (showAdvanced) "Hide advanced" else "Advanced: relay key override"
                        )
                    }
                    if (showAdvanced) {
                        OutlinedTextField(
                            value = viewModel.relayPublicKeyInput,
                            onValueChange = { viewModel.relayPublicKeyInput = it.trim() },
                            label = { Text("Relay public key") },
                            placeholder = { Text("64 hex characters") },
                            singleLine = true,
                            supportingText = {
                                Text(
                                    "Pinned relay key, epoch ${viewModel.relayKeyEpoch}. Bundled " +
                                        "with the app and updated by app updates; edit only as " +
                                        "an advanced override.",
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            SectionCard("Identity & provisioning") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    KeyField(
                        label = "PHONE ID",
                        value = viewModel.relayPhoneId,
                        title = "Phone ID",
                        description = "Identifies this phone to the relay and is sent to the " +
                            "scooter automatically over your paired LAN connection.",
                    )
                    KeyField(
                        label = "PHONE IDENTITY PUBLIC KEY",
                        value = viewModel.relayPhoneIdentityPublicKey,
                        title = "Phone identity public key",
                        description = "Sent to the scooter automatically over your paired LAN " +
                            "connection when the app opens or you tap Send below, so the " +
                            "scooter can authorize this phone. It is not a secret.",
                    )
                    OutlinedButton(
                        onClick = viewModel::pushRelaySettingsToScooter,
                        enabled = !viewModel.isPushingRelayKeys,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (viewModel.isPushingRelayKeys) {
                            Text("Sending…")
                        } else {
                            Text("Send relay keys to scooter")
                        }
                    }
                    viewModel.relayProvisionMessage?.let { message ->
                        CalloutBanner(message, MaterialTheme.colorScheme.primary)
                    }
                    viewModel.relayProvisionError?.let { message ->
                        CalloutBanner(message, MaterialTheme.colorScheme.error)
                    }
                }
            }

            SectionCard("Sync status") {
                SignalList(syncStatusItems(status, nowMillis).map { it.label to it.value })
            }

            if (viewModel.syncedSummaries.isNotEmpty()) {
                SectionCard("Synced history") {
                    for (summary in viewModel.syncedSummaries) {
                        Text(
                            "${summary.scooterIdHex.take(8)}… · ${summary.recordCount} records " +
                                "· seq ${summary.firstSequence}–${summary.lastSequence}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            if (viewModel.syncGaps.isNotEmpty()) {
                SectionCard("Advisory gaps") {
                    for (gap in viewModel.syncGaps) {
                        Text(
                            "${gap.scooterIdHex.take(8)}… · ${gap.firstSequence}–${gap.lastSequence} " +
                                "· ${gap.reason}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            Text(
                "A relay gap is advisory: it never advances the stored watermark and never " +
                    "asserts loss. Acks are sent only after records are stored durably. " +
                    "Switching between the local scooter and the relay resumes from the same " +
                    "stored watermark, so records are never re-stored or lost.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RelayHeaderCard(status: SyncStatus, nowMillis: Long) {
    val label = when {
        status.phase == SyncPhase.ERROR -> "Error"
        status.phase == SyncPhase.STOPPED -> "Stopped"
        status.connected -> "Syncing"
        status.running -> "Connecting"
        else -> "Off"
    }
    val color = when {
        status.phase == SyncPhase.ERROR -> MaterialTheme.colorScheme.error
        status.connected -> NightDash.Success
        status.running -> NightDash.Warning
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    DashCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusPill(label, color)
            }
            syncBanner(status, nowMillis)?.let { banner ->
                Text(
                    banner,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status.phase == SyncPhase.ERROR) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * Read-only view of a routing key/id with hidden-by-default truncation plus
 * copy and reveal controls. These values are public routing handles, not
 * secret keys.
 */
@Composable
private fun KeyField(
    label: String,
    value: String,
    title: String,
    description: String,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    var revealed by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_500)
            copied = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (value.isBlank()) {
            Text(
                "Not provisioned yet",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (revealed) value else abbreviateKey(value),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    maxLines = if (revealed) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = { revealed = !revealed }) {
                    Text(if (revealed) "Hide" else "Show")
                }
                TextButton(
                    onClick = {
                        scope.launch {
                            clipboard.setClipEntry(
                                ClipEntry(ClipData.newPlainText(title, value)),
                            )
                            copied = true
                        }
                    },
                ) {
                    Text(if (copied) "Copied" else "Copy")
                }
            }
        }
        Text(
            description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun abbreviateKey(value: String): String =
    if (value.length <= 20) value else value.take(12) + "…" + value.takeLast(8)

/** How often the retry countdown recomposes while a retry is scheduled. */
private const val COUNTDOWN_TICK_MS = 250L
