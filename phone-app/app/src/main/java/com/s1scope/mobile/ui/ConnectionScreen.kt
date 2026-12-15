package com.s1scope.mobile.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.s1scope.mobile.AppViewModel
import com.s1scope.mobile.data.discovery.DiscoveredScooter

@Composable
fun ConnectionScreen(
    viewModel: AppViewModel,
    onHistory: () -> Unit,
    onRelay: () -> Unit,
) {
    // Discover only while the screen is resumed; manual entry works regardless.
    LifecycleResumeEffect(Unit) {
        viewModel.startDiscovery()
        onPauseOrDispose { viewModel.stopDiscovery() }
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 24.dp),
        ) {
            Text(
                "S1 Scope",
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "Read-only telemetry for your S1",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(24.dp))

            Card(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "Connect to the scooter",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    NearbyScooters(viewModel)
                    OutlinedTextField(
                        value = viewModel.hostInput,
                        onValueChange = { viewModel.hostInput = it },
                        label = { Text("Scooter host") },
                        placeholder = { Text("192.168.1.42") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = viewModel.portInput,
                        onValueChange = { viewModel.portInput = it.filter(Char::isDigit).take(5) },
                        label = { Text("Port") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !viewModel.usePairingCode,
                            onClick = { viewModel.usePairingCode = false },
                            label = { Text("API key") },
                        )
                        FilterChip(
                            selected = viewModel.usePairingCode,
                            onClick = { viewModel.usePairingCode = true },
                            label = { Text("Pairing code") },
                        )
                    }

                    if (viewModel.usePairingCode) {
                        OutlinedTextField(
                            value = viewModel.pairingCodeInput,
                            onValueChange = {
                                viewModel.pairingCodeInput = it.filter(Char::isDigit).take(6)
                            },
                            label = { Text("6-digit pairing code") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "The code is shown on the scooter head unit. Pairing is single-use and returns the API key.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        OutlinedTextField(
                            value = viewModel.apiKeyInput,
                            onValueChange = { viewModel.apiKeyInput = it },
                            label = { Text("API key") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    viewModel.connectionError?.let { message ->
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                message,
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }

                    viewModel.healthMessage?.let { message ->
                        Text(
                            message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }

                    TextButton(
                        onClick = viewModel::testConnection,
                        enabled = !viewModel.isCheckingHealth && !viewModel.isConnecting,
                    ) {
                        Text(if (viewModel.isCheckingHealth) "Checking…" else "Check reachability")
                    }

                    Button(
                        onClick = {
                            if (viewModel.usePairingCode) viewModel.pairAndConnect()
                            else viewModel.connect()
                        },
                        enabled = !viewModel.isConnecting,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (viewModel.isConnecting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = LocalContentColor.current,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Connecting…")
                        } else {
                            Text(if (viewModel.usePairingCode) "Pair & connect" else "Connect")
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // The BMS does not report a reliable pack capacity, so Wh/km is
            // only available once the user supplies one here.
            Card(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "Ride efficiency",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    OutlinedTextField(
                        value = viewModel.packCapacityWhInput,
                        onValueChange = { value ->
                            viewModel.packCapacityWhInput = value
                                .filter { it.isDigit() || it == '.' || it == ',' }
                                .take(8)
                        },
                        label = { Text("Scooter battery capacity (Wh)") },
                        placeholder = { Text("e.g. 1170") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "Used to show Wh/km next to %/km in ride summaries. Leave it empty " +
                            "if you do not know the pack capacity.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    viewModel.packCapacityError?.let { message ->
                        Text(
                            message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Button(
                        onClick = viewModel::savePackCapacityWh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Save capacity")
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.align(Alignment.CenterHorizontally),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onHistory) { Text("Ride history") }
                TextButton(onClick = onRelay) { Text("Relay sync") }
            }

            Text(
                "The app only reads telemetry from the scooter. Connection settings are stored on this phone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * mDNS results for `_ola-telemetry._tcp`. Tapping a row only fills the form
 * below; the key or pairing code is still required, so manual entry stays the
 * fallback when nothing is found.
 */
@Composable
private fun NearbyScooters(viewModel: AppViewModel) {
    val discovery by viewModel.discoveryState.collectAsState()

    Text(
        "Nearby scooters",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    for (scooter in discovery.scooters) {
        DiscoveredScooterRow(scooter) { viewModel.useDiscoveredScooter(scooter) }
    }

    when {
        discovery.error != null -> Column {
            Text(
                discovery.error.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            TextButton(onClick = viewModel::retryDiscovery) { Text("Search again") }
        }

        discovery.scooters.isEmpty() && discovery.searching -> SearchingRow()

        discovery.scooters.isEmpty() -> Text(
            "No scooters found. Make sure the scooter and this phone are on the same " +
                "Wi-Fi network, or enter the host manually.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        discovery.searching -> SearchingRow()
    }
}

@Composable
private fun SearchingRow() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(8.dp))
        Text(
            "Searching on this network…",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun DiscoveredScooterRow(scooter: DiscoveredScooter, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    scooter.serviceName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    "${scooter.host}:${scooter.port}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "Use",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
