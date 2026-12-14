package com.s1scope.mobile.ui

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.s1scope.mobile.AppViewModel

@Composable
fun ConnectionScreen(
    viewModel: AppViewModel,
    onHistory: () -> Unit,
    onRelay: () -> Unit,
) {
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
