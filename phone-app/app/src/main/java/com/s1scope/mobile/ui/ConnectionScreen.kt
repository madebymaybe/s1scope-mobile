package com.s1scope.mobile.ui

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.s1scope.mobile.AppViewModel
import com.s1scope.mobile.ble.BlePermissions
import com.s1scope.mobile.ble.BleProximityAdvertisingState
import com.s1scope.mobile.ble.BleUnlockProgress
import com.s1scope.mobile.data.discovery.DiscoveredScooter

@Composable
fun ConnectionScreen(
    viewModel: AppViewModel,
    onHistory: () -> Unit,
    onRelay: () -> Unit,
    onBack: (() -> Unit)? = null,
    onUnpaired: () -> Unit = {},
) {
    // Discover only while the screen is resumed; manual entry works regardless.
    LifecycleResumeEffect(Unit) {
        viewModel.startDiscovery()
        onPauseOrDispose { viewModel.stopDiscovery() }
    }

    // The default flow is discovery + pairing code; host/port/API-key entry
    // is tucked away behind "Advanced" so the first connection is short.
    var showAdvanced by remember { mutableStateOf(false) }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 24.dp),
        ) {
            // The setup menu has no back on first run; a returning user gets
            // back to the home screen.
            if (onBack != null) {
                TextButton(onClick = onBack) { Text("Back") }
            }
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
                    NearbyScooters(viewModel, onUnpaired = onUnpaired)
                    // Collapsed: the pairing code is the whole form (the host
                    // comes from discovery). Advanced: full manual entry.
                    val pairingNow = if (showAdvanced) {
                        viewModel.usePairingCode
                    } else {
                        viewModel.pairingCodeInput.isNotBlank()
                    }

                    if (showAdvanced) {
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

                        TextButton(
                            onClick = viewModel::testConnection,
                            enabled = !viewModel.isCheckingHealth && !viewModel.isConnecting,
                        ) {
                            Text(if (viewModel.isCheckingHealth) "Checking…" else "Check reachability")
                        }
                    } else {
                        OutlinedTextField(
                            value = viewModel.pairingCodeInput,
                            onValueChange = {
                                viewModel.pairingCodeInput = it.filter(Char::isDigit).take(6)
                            },
                            label = { Text("6-digit pairing code") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            supportingText = {
                                Text(
                                    "Shown on the scooter head unit. Leave empty to connect " +
                                        "with the saved API key."
                                )
                            },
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

                    Button(
                        onClick = {
                            if (pairingNow) viewModel.pairAndConnect()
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
                            Text(if (pairingNow) "Pair & connect" else "Connect")
                        }
                    }

                    TextButton(onClick = { showAdvanced = !showAdvanced }) {
                        Text(if (showAdvanced) "Hide manual entry" else "Advanced: manual entry")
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
                        onValueChange = viewModel::onPackCapacityInputChange,
                        label = { Text("Scooter battery capacity (Wh)") },
                        placeholder = { Text("e.g. 1170") },
                        singleLine = true,
                        isError = viewModel.packCapacityError != null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        supportingText = {
                            val error = viewModel.packCapacityError
                            val saved = viewModel.packCapacityMessage
                            when {
                                error != null -> Text(error)
                                saved != null -> Text(saved)
                                else -> Text(
                                    "Used to show Wh/km next to %/km in ride summaries. " +
                                        "Leave it empty if you do not know the pack capacity.",
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = viewModel::savePackCapacityWh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Save capacity")
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            BleUnlockSection(viewModel)

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.align(Alignment.CenterHorizontally),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onHistory) { Text("Ride history") }
                TextButton(onClick = onRelay) { Text("Relay sync") }
            }

            Text(
                "Connection settings are stored on this phone. BLE unlock is experimental " +
                    "and log-only on the scooter for now (see above).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Experimental BLE unlock: shared-secret connection unlock plus the
 * proximity advertising toggle. Runtime Bluetooth permissions are requested
 * at the moment of use (unlock tap / toggle on) with the rationale shown in
 * this section; a denial surfaces an honest message and changes nothing.
 * The scooter side must have the matching toggle on and the same secret —
 * and until CAN actuation is wired it only authenticates and logs requests,
 * so a "successful" attempt never means the vehicle unlocked.
 */
@Composable
private fun BleUnlockSection(viewModel: AppViewModel) {
    val context = LocalContext.current
    var pendingForProximity by remember { mutableStateOf<Boolean?>(null) }

    fun runGranted(forProximity: Boolean) {
        if (forProximity) viewModel.setBleProximityAdvertising(true)
        else viewModel.lockOrUnlockViaBle()
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        val forProximity = pendingForProximity
        pendingForProximity = null
        if (forProximity == null) return@rememberLauncherForActivityResult
        val required = if (forProximity) {
            BlePermissions.requiredForAdvertise(Build.VERSION.SDK_INT)
        } else {
            BlePermissions.requiredForUnlock(Build.VERSION.SDK_INT)
        }
        if (BlePermissions.missing(context, required).isEmpty()) {
            runGranted(forProximity)
        } else {
            viewModel.onBlePermissionsDenied(forProximity)
        }
    }

    fun requestPermissionsThenRun(forProximity: Boolean) {
        val required = if (forProximity) {
            BlePermissions.requiredForAdvertise(Build.VERSION.SDK_INT)
        } else {
            BlePermissions.requiredForUnlock(Build.VERSION.SDK_INT)
        }
        val missing = BlePermissions.missing(context, required)
        if (missing.isEmpty()) {
            runGranted(forProximity)
        } else {
            pendingForProximity = forProximity
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    val progress = viewModel.bleUnlockProgress
    val unlockBusy = progress is BleUnlockProgress.Scanning ||
        progress is BleUnlockProgress.Connecting ||
        progress is BleUnlockProgress.Authenticating
    // The connection form is seeded from the saved LAN settings (and updated
    // by pair/connect), so its host/API key presence is the saved-settings
    // presence the LAN fetch needs.
    val hasLanConnectionSettings =
        viewModel.hostInput.isNotBlank() && viewModel.apiKeyInput.isNotBlank()
    val proximityState by viewModel.bleProximityStatus.collectAsState()

    Card(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "BLE unlock (experimental)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                "The matching toggles and the same BLE secret must be set on the scooter. " +
                    "Vehicle actuation is log-only until CAN unlock is wired: a successful " +
                    "request is authenticated and logged by the scooter, but the vehicle is " +
                    "not unlocked.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Bluetooth permission (and Location on Android 11 and older, for BLE " +
                    "scanning) is asked for only when you tap Unlock or turn on proximity " +
                    "advertising.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = viewModel.bleSecretInput,
                onValueChange = viewModel::onBleSecretInputChange,
                label = { Text("BLE secret (64 hex chars)") },
                placeholder = { Text("Same secret as on the scooter") },
                singleLine = true,
                isError = viewModel.bleSecretError != null,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                supportingText = {
                    val error = viewModel.bleSecretError
                    when {
                        error != null -> Text(error)
                        viewModel.bleSecretSaved && viewModel.bleSecretInput.isEmpty() ->
                            Text("•••••• saved")
                        viewModel.bleSecretMessage != null ->
                            Text(viewModel.bleSecretMessage.orEmpty())
                        else -> Text(
                            "32 bytes as 64 hex characters. Turning the secret over on the " +
                                "scooter means this phone must be updated with the new value.",
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = viewModel::saveBleSecret,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Save secret")
                }
                TextButton(
                    onClick = viewModel::clearBleSecret,
                    enabled = viewModel.bleSecretSaved || viewModel.bleSecretInput.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Clear secret")
                }
            }

            Button(
                onClick = viewModel::fetchBleSecretFromScooter,
                enabled = hasLanConnectionSettings && !viewModel.isFetchingBleSecret,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (viewModel.isFetchingBleSecret) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = LocalContentColor.current,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Fetching secret…")
                } else {
                    Text("Fetch secret from scooter (LAN)")
                }
            }
            when {
                viewModel.bleSecretFetchError != null -> Text(
                    viewModel.bleSecretFetchError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                viewModel.bleSecretFetchMessage != null -> Text(
                    viewModel.bleSecretFetchMessage.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                !hasLanConnectionSettings && !viewModel.isFetchingBleSecret -> Text(
                    "Fill the scooter host and API key in the connection settings above " +
                        "(or pair first) to fetch the secret over the LAN. Manual paste " +
                        "above still works.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> Unit
            }

            Button(
                onClick = { requestPermissionsThenRun(forProximity = false) },
                enabled = viewModel.bleSecretSaved && !unlockBusy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (unlockBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = LocalContentColor.current,
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    when (progress) {
                        BleUnlockProgress.Scanning -> "Searching over BLE…"
                        BleUnlockProgress.Connecting -> "Connecting…"
                        BleUnlockProgress.Authenticating -> "Authenticating…"
                        else -> if (viewModel.bleActionIsLock) {
                            "Lock via BLE"
                        } else {
                            "Unlock via BLE"
                        }
                    },
                )
            }
            when (progress) {
                is BleUnlockProgress.Done -> Text(
                    progress.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                is BleUnlockProgress.Failed -> Text(
                    progress.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                BleUnlockProgress.Idle -> if (!viewModel.bleSecretSaved) {
                    Text(
                        "Save the scooter's BLE secret to enable unlock.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                else -> Unit
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Switch(
                    checked = viewModel.bleProximityEnabled,
                    onCheckedChange = { enabled ->
                        if (enabled) {
                            requestPermissionsThenRun(forProximity = true)
                        } else {
                            viewModel.setBleProximityAdvertising(false)
                        }
                    },
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "Advertise for proximity unlock",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    val proximityError = viewModel.bleProximityError
                    when {
                        proximityError != null -> Text(
                            proximityError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        proximityState is BleProximityAdvertisingState.Advertising -> Text(
                            "Advertising now.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        proximityState is BleProximityAdvertisingState.Failed -> Text(
                            (proximityState as BleProximityAdvertisingState.Failed).message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        proximityState is BleProximityAdvertisingState.Stopped -> Text(
                            if (viewModel.bleProximityEnabled) {
                                "Not advertising. Turn the toggle off and on to restart it."
                            } else {
                                "Not advertising."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        viewModel.bleProximityEnabled -> Text(
                            "Not advertising. Turn the toggle off and on to restart it.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> Text(
                            "Off.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/**
 * mDNS results for `_ola-telemetry._tcp`. Tapping a row only fills the form
 * below; the key or pairing code is still required, so manual entry stays the
 * fallback when nothing is found.
 */
@Composable
private fun NearbyScooters(viewModel: AppViewModel, onUnpaired: () -> Unit) {
    val discovery by viewModel.discoveryState.collectAsState()

    // Exactly one scooter on the network: prefill it, so the pairing code is
    // the only thing left to type.
    LaunchedEffect(discovery.scooters) {
        val only = discovery.scooters.singleOrNull() ?: return@LaunchedEffect
        if (viewModel.hostInput.isBlank()) viewModel.useDiscoveredScooter(only)
    }

    // The search spinner must not run forever: on networks where mDNS is
    // filtered (or the scooter's advert cannot be seen), say so and point at
    // the saved/manual path after a short wait.
    var searchTimedOut by remember { mutableStateOf(false) }
    LaunchedEffect(discovery.searching, discovery.scooters) {
        searchTimedOut = false
        if (discovery.searching && discovery.scooters.isEmpty()) {
            kotlinx.coroutines.delay(10_000)
            searchTimedOut = true
        }
    }

    // The scooter this phone is already paired with: connect in one tap
    // without waiting for (or needing) discovery.
    viewModel.pairedScooter?.let { paired ->
        Text(
            "Paired scooter",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DiscoveredScooterRow(
            DiscoveredScooter("Paired scooter", paired.host, paired.port),
            actionLabel = "Connect",
        ) { viewModel.connectToPairedScooter() }
        // Forgetting the scooter is the only way back to the first-run setup
        // menu. The user chooses whether local history survives it.
        var showUnpairDialog by remember { mutableStateOf(false) }
        TextButton(onClick = { showUnpairDialog = true }) {
            Text("Unpair this scooter")
        }
        if (showUnpairDialog) {
            AlertDialog(
                onDismissRequest = { showUnpairDialog = false },
                title = { Text("Unpair this scooter?") },
                text = {
                    Text(
                        "The app forgets the saved connection and the BLE secret, and the " +
                            "setup menu is shown again. Choose whether to keep the ride and " +
                            "charge history on this phone."
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showUnpairDialog = false
                            viewModel.unpairScooter(deleteHistory = false)
                            onUnpaired()
                        }
                    ) { Text("Unpair, keep history") }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            showUnpairDialog = false
                            viewModel.unpairScooter(deleteHistory = true)
                            onUnpaired()
                        }
                    ) { Text("Unpair and delete history") }
                },
            )
        }
    }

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

        discovery.scooters.isEmpty() && discovery.searching ->
            if (searchTimedOut) {
                Text(
                    "Still searching, but nothing found yet. You can connect with the saved " +
                        "address below, or open Advanced to enter one.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                SearchingRow()
            }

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
private fun DiscoveredScooterRow(
    scooter: DiscoveredScooter,
    actionLabel: String = "Use",
    onClick: () -> Unit,
) {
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
                actionLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
