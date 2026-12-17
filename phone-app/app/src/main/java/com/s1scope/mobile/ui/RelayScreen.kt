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
import androidx.compose.ui.unit.dp
import com.s1scope.mobile.AppViewModel
import com.s1scope.mobile.data.sync.SyncedSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Minimal relay settings and sync status. Records arrive over the outbound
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

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Relay sync") },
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
            SectionCard("Sync endpoints") {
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
                OutlinedTextField(
                    value = viewModel.relayPublicKeyInput,
                    onValueChange = { viewModel.relayPublicKeyInput = it.trim() },
                    label = { Text("Relay public key") },
                    placeholder = { Text("64 hex characters") },
                    singleLine = true,
                    supportingText = {
                        Text("Provision this once from the relay administrator; it pins relay authentication.")
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                ToggleRow(
                    label = "Prefer local scooter sync",
                    checked = viewModel.preferLocalSync,
                    onCheckedChange = { viewModel.preferLocalSync = it },
                )
                Text(
                    "When the scooter is reachable on this network, sync goes directly to it " +
                        "(port 50052, using your saved scooter API key) and falls back to the " +
                        "relay below when it is not. Local sync must be enabled on the scooter.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ToggleRow(
                    label = "Enable relay sync (fallback)",
                    checked = viewModel.relayEnabled,
                    onCheckedChange = { viewModel.relayEnabled = it },
                )
                Text(
                    "The relay is the remote fallback. Sync still runs locally when this is off, " +
                        "as long as a scooter connection is saved.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "Phone ID",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PhoneIdRow(viewModel.relayPhoneId)
                Text(
                    "Phone identity public key",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PhoneIdRow(
                    phoneId = viewModel.relayPhoneIdentityPublicKey,
                    title = "Phone identity public key",
                    description = "Copy this public key into S1Scope Node → Companion settings " +
                        "so the scooter can authorize this phone. It is not a secret.",
                )
                viewModel.relaySettingsError?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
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
            }

            SectionCard("Sync status") {
                syncBanner(status, nowMillis)?.let { banner ->
                    Text(
                        banner,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (status.connected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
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
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * Read-only view of the persisted 16-byte phone id with a copy button. The id
 * is a routing handle, not a secret key, so showing and copying it is safe.
 */
@Composable
private fun PhoneIdRow(
    phoneId: String,
    title: String = "Phone ID",
    description: String = "This ID identifies this phone to the relay. Enter or register it on the scooter " +
        "under S1Scope Node → Companion settings.",
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_500)
            copied = false
        }
    }

    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                phoneId,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
            )
            TextButton(
                onClick = {
                    scope.launch {
                        clipboard.setClipEntry(
                            ClipEntry(ClipData.newPlainText(title, phoneId)),
                        )
                        copied = true
                    }
                },
            ) {
                Text(if (copied) "Copied" else "Copy")
            }
        }
        Text(
            description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** How often the retry countdown recomposes while a retry is scheduled. */
private const val COUNTDOWN_TICK_MS = 250L
