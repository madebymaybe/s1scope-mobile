package com.s1scope.mobile.ui

import android.content.Intent
import android.net.Uri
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.s1scope.mobile.AppViewModel
import com.s1scope.mobile.BuildConfig
import com.s1scope.mobile.ble.BlePermissions
import com.s1scope.mobile.ble.BleProximityAdvertisingState
import com.s1scope.mobile.ble.BleUnlockProgress
import com.s1scope.mobile.data.PairingQr
import com.s1scope.mobile.data.QrPhotoDecoder
import com.s1scope.mobile.data.discovery.DiscoveredScooter
import java.io.File

@Composable
fun ConnectionScreen(
    viewModel: AppViewModel,
    onRelay: () -> Unit,
    onBackup: () -> Unit,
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
    var qrScanError by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val qrScanLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
    ) { success ->
        if (!success) return@rememberLauncherForActivityResult
        val file = File(File(context.cacheDir, "qr"), "pairing-scan.jpg")
        val pairing = QrPhotoDecoder.decode(file)?.let(PairingQr::parse)
        if (pairing == null) {
            qrScanError =
                "No S1Scope pairing QR found in the photo. Hold the QR flat and try again, " +
                    "or use manual entry."
        } else {
            qrScanError = null
            viewModel.pairFromQr(pairing.host, pairing.port, pairing.code)
        }
    }
    fun launchQrScan() {
        qrScanError = null
        val dir = File(context.cacheDir, "qr").apply { mkdirs() }
        val file = File(dir, "pairing-scan.jpg")
        if (file.exists()) file.delete()
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file,
        )
        try {
            qrScanLauncher.launch(uri)
        } catch (_: Exception) {
            qrScanError = "Could not open the camera app to scan the pairing QR."
        }
    }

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
                "S1SCOPE",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                if (onBack == null) "Connect your scooter" else "Settings",
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                if (onBack == null) {
                    "Read-only telemetry for your S1. Join the scooter's Wi-Fi network once, " +
                        "then pair with the code on its dash."
                } else {
                    "Manage this scooter, display details, BLE unlock and connection settings."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))

            NodeInstallCard(viewModel)

            Spacer(Modifier.height(16.dp))

            DashCard(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        if (onBack == null) "Step 1 · Pair or connect" else "Connect to the scooter",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Button(
                        onClick = { launchQrScan() },
                        enabled = !viewModel.isConnecting,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Scan pairing QR")
                    }
                    Text(
                        "Scan the QR shown on the S1Scope Node screen. The app reads it from " +
                            "a camera photo and connects in one step.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    qrScanError?.let { message ->
                        CalloutBanner(message, MaterialTheme.colorScheme.error)
                    }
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

                    if (onBack == null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Checkbox(
                                checked = viewModel.onboardingUseDeveloperRelay,
                                onCheckedChange = {
                                    viewModel.onboardingUseDeveloperRelay = it
                                },
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "Use developer's relay for remote sync",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    "Relay uses TLS and authenticated device streams. Payload-level " +
                                        "end-to-end encryption is not implemented yet. The scooter " +
                                        "cannot sync over mobile data for now because Ola blocks " +
                                        "non-Ola connections; remote relay sync works when the " +
                                        "scooter is on Wi-Fi.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    viewModel.connectionError?.let { message ->
                        CalloutBanner(message, MaterialTheme.colorScheme.error)
                    }

                    viewModel.healthMessage?.let { message ->
                        CalloutBanner(message, MaterialTheme.colorScheme.primary)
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

                    OutlinedButton(
                        onClick = { viewModel.disconnect() },
                        enabled = viewModel.isConnected || viewModel.hasConfiguredSession,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Text("Disconnect")
                    }

                    TextButton(onClick = { showAdvanced = !showAdvanced }) {
                        Text(if (showAdvanced) "Hide manual entry" else "Advanced: manual entry")
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // The BMS does not report a reliable pack capacity, so Wh/km is
            // only available once the user supplies one here.
            DashCard(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "Ride efficiency",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary,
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

            SectionCard("Display") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Advanced details",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            "Show all telemetry fields on the home screen, including hidden " +
                                "location, battery, charging, vehicle and ride-link details.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = viewModel.advancedDetailsEnabled,
                        onCheckedChange = viewModel::updateAdvancedDetailsEnabled,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            SectionCard("History & backup") {
                Text(
                    "Back up or restore rides, synced records, gaps and pack capacity.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onBackup,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Backup & restore history")
                }
            }

            Spacer(Modifier.height(16.dp))

            SectionCard("Sync & network") {
                Text(
                    "Relay host, local sync preference, phone identity and provisioning.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onRelay,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Connection settings")
                }
            }

            Spacer(Modifier.height(16.dp))

            SectionCard("App updates") {
                Text(
                    "Installed: S1Scope Mobile ${BuildConfig.VERSION_NAME} " +
                        "(build ${BuildConfig.VERSION_CODE})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                viewModel.updateCheckMessage?.let { message ->
                    Spacer(Modifier.height(6.dp))
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val update = viewModel.updateInfo
                if (update != null && !viewModel.updateDialogVisible) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Update available: ${update.versionName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = { viewModel.checkForUpdates() },
                    enabled = !viewModel.checkingForUpdate,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (viewModel.checkingForUpdate) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = LocalContentColor.current,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Checking.")
                    } else {
                        Text("Check for updates")
                    }
                }
                if (update != null && !viewModel.updateDialogVisible) {
                    TextButton(
                        onClick = {
                            try {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(update.apkUrl)),
                                )
                            } catch (_: Exception) {
                                // Best-effort; the release URL is documented in the user guide.
                            }
                        },
                    ) { Text("Open download") }
                }
            }

            Spacer(Modifier.height(16.dp))

            BleUnlockSection(viewModel)

            Spacer(Modifier.height(8.dp))

            Text(
                "Connection settings are stored on this phone. BLE unlock is experimental " +
                    "and can actuate the scooter; verify it is parked and in sight first.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Install or update S1Scope Node on the scooter from this phone over ADB.
 * On a fresh scooter this also sets up ADB access for this phone (keeping
 * keys already authorized, e.g. OpenDash's). Parked scooter only.
 */
@Composable
private fun NodeInstallCard(viewModel: AppViewModel) {
    val clipboard = LocalClipboardManager.current
    LaunchedEffect(Unit) {
        viewModel.seedNodeHost()
        viewModel.refreshNodeRelease()
    }
    val installed = viewModel.nodeInstalled
    val latest = viewModel.nodeReleaseInfo
    val installLabel = when {
        installed == null -> "Install S1Scope Node"
        latest != null && latest.versionCode > installed.versionCode -> "Update S1Scope Node"
        else -> "Reinstall S1Scope Node"
    }

    SectionCard("S1Scope Node on this scooter", Modifier.fillMaxWidth()) {
        Text(
            "No computer needed: this phone downloads S1Scope Node, checks it, and installs it on the scooter over the same Wi-Fi. " +
                "On a fresh scooter it also authorizes this phone for ADB, keeping any keys already authorized (including OpenDash Companion's). " +
                "Only with the scooter parked — installing restarts the dash screen briefly.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = viewModel.nodeHostInput,
            onValueChange = { viewModel.nodeHostInput = it.trim() },
            label = { Text("Scooter address") },
            placeholder = { Text("192.168.1.42") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            supportingText = {
                Text("Same Wi-Fi as the scooter. ADB uses port 5555 on this address.")
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            when {
                installed != null -> "On the scooter: S1Scope Node ${installed.versionName}"
                viewModel.nodeStatusChecked -> "On the scooter: S1Scope Node not installed"
                else -> "On the scooter: not checked yet"
            } + (latest?.let { " · Latest release: ${it.versionName}" } ?: ""),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        viewModel.nodeProgress?.let { progress ->
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        }
        if (viewModel.nodeBusy) {
            viewModel.nodeStage?.let { stage ->
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(stage, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        viewModel.nodeMessage?.let { message ->
            Spacer(Modifier.height(8.dp))
            CalloutBanner(
                message,
                if (viewModel.nodeIsError) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = { viewModel.installOrUpdateNode() },
            enabled = !viewModel.nodeBusy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(installLabel)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { viewModel.checkNodeOnScooter() },
                enabled = !viewModel.nodeBusy,
                modifier = Modifier.weight(1f),
            ) { Text("Check scooter") }
            OutlinedButton(
                onClick = { viewModel.setupNodeAdbAccess() },
                enabled = !viewModel.nodeBusy,
                modifier = Modifier.weight(1f),
            ) { Text("Set up scooter access") }
        }
        viewModel.nodeAdbPublicKey?.let { keyLine ->
            Spacer(Modifier.height(10.dp))
            Text(
                "This phone's ADB key — only needed if automatic setup is not supported on this scooter. " +
                    "Authorize it with a computer (`adb` key injection), then retry:",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                keyLine,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
            TextButton(onClick = { clipboard.setText(AnnotatedString(keyLine)) }) {
                Text("Copy ADB key")
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "ADB access uses the scooter's diagnostics service. Accessing the head unit this way is not offered by Ola and may affect warranty. " +
                "S1Scope Node itself is read-only telemetry.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Experimental BLE unlock: shared-secret connection unlock plus the
 * proximity advertising toggle. Runtime Bluetooth permissions are requested
 * at the moment of use (unlock tap / toggle on) with the rationale shown in
 * this section; a denial surfaces an honest message and changes nothing.
 * The primary path provisions the scooter in one tap over the paired LAN API;
 * manual secret entry and rotation stay under Advanced.
 */
@Composable
private fun BleUnlockSection(viewModel: AppViewModel) {
    val context = LocalContext.current
    var pendingForProximity by remember { mutableStateOf<Boolean?>(null) }
    var showBleAdvanced by remember { mutableStateOf(false) }
    var showBleSetupDialog by remember { mutableStateOf(false) }
    var setupProximity by remember { mutableStateOf(false) }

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

    DashCard(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "BLE unlock (experimental)",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                "Experimental: a successful request sends a lock/unlock command to the " +
                    "scooter. Keep the scooter parked and in sight for first use. Bluetooth " +
                    "permission is asked only when you use it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                if (viewModel.bleSecretSaved) {
                    "BLE unlock is ready on this phone."
                } else {
                    "BLE unlock is not set up yet."
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (viewModel.bleSecretSaved) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Button(
                onClick = { showBleSetupDialog = true },
                enabled = hasLanConnectionSettings && !viewModel.isSettingUpBle &&
                    !viewModel.isFetchingBleSecret,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (viewModel.isSettingUpBle) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = LocalContentColor.current,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Setting up…")
                } else {
                    Text(
                        if (viewModel.bleSecretSaved) {
                            "Re-set up BLE unlock"
                        } else {
                            "Set up BLE unlock"
                        },
                    )
                }
            }
            when {
                viewModel.bleSecretFetchError != null -> CalloutBanner(
                    viewModel.bleSecretFetchError.orEmpty(),
                    MaterialTheme.colorScheme.error,
                )
                viewModel.bleSecretFetchMessage != null -> CalloutBanner(
                    viewModel.bleSecretFetchMessage.orEmpty(),
                    MaterialTheme.colorScheme.primary,
                )
                !hasLanConnectionSettings && !viewModel.isSettingUpBle -> Text(
                    "Pair with the scooter over LAN first, then set up BLE unlock from here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> Unit
            }
            TextButton(onClick = { showBleAdvanced = !showBleAdvanced }) {
                Text(
                    if (showBleAdvanced) {
                        "Hide manual BLE settings"
                    } else {
                        "Advanced: manual BLE settings"
                    }
                )
            }
            if (showBleAdvanced) {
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
                enabled = hasLanConnectionSettings && !viewModel.isFetchingBleSecret &&
                    !viewModel.isSettingUpBle,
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
            } // showBleAdvanced

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Switch(
                    checked = viewModel.bleProximityEnabled,
                    enabled = viewModel.bleSecretSaved,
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
    if (showBleSetupDialog) {
        AlertDialog(
            onDismissRequest = { showBleSetupDialog = false },
            title = { Text("Set up BLE unlock?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "This asks the scooter to create or reuse its BLE secret and enable " +
                            "connection unlock from this phone. Unlocking is experimental and " +
                            "can actuate the scooter; keep it parked and in sight for first use."
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Switch(
                            checked = setupProximity,
                            onCheckedChange = { setupProximity = it },
                        )
                        Text(
                            "Also enable proximity unlock on the scooter",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showBleSetupDialog = false
                        viewModel.setupBleUnlock(setupProximity)
                    },
                ) {
                    Text("Set up")
                }
            },
            dismissButton = {
                TextButton(onClick = { showBleSetupDialog = false }) { Text("Cancel") }
            },
        )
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
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "The app forgets the saved connection and BLE secret, and the " +
                                "setup screen returns."
                        )
                        Text(
                            "Keep history: rides, synced records and charging history stay " +
                                "on this phone.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            "Delete history: removes all rides, synced records and charging " +
                                "history from this phone. This cannot be undone.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            showUnpairDialog = false
                            viewModel.unpairScooter(deleteHistory = false)
                            onUnpaired()
                        }
                    ) { Text("Keep history & unpair") }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = { showUnpairDialog = false }) { Text("Cancel") }
                        TextButton(
                            onClick = {
                                showUnpairDialog = false
                                viewModel.unpairScooter(deleteHistory = true)
                                onUnpaired()
                            },
                            colors = ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                        ) { Text("Delete history") }
                    }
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
