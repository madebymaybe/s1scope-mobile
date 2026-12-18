package com.s1scope.mobile.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.s1scope.mobile.AppViewModel
import com.s1scope.mobile.ui.theme.NightDash
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Export/import the phone's history.
 *
 * The file is chosen through the system document picker so it survives an
 * uninstall. The optional password encrypts the export (Argon2id +
 * ChaCha20-Poly1305); restoring an encrypted file asks for the same password.
 * Credentials and device identity are never part of a backup.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupRestoreScreen(viewModel: AppViewModel, onBack: () -> Unit) {
    var password by rememberSaveable { mutableStateOf("") }
    var passwordVisible by rememberSaveable { mutableStateOf(false) }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(BACKUP_MIME_TYPE),
    ) { uri ->
        if (uri != null) viewModel.exportHistoryBackup(uri, password)
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.importHistoryBackup(uri, password)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("History backup") },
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
            DashCard(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "PORTABLE FILE",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                        if (password.isBlank()) {
                            StatusPill("Unencrypted", NightDash.Warning)
                        } else {
                            StatusPill("Encrypted", NightDash.Success)
                        }
                    }
                    Text(
                        "Back up rides, synced records, gaps and pack capacity to a file " +
                            "that survives reinstalling the app. Pairing keys, API keys and " +
                            "BLE secrets are never included.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SectionCard("Optional password") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Backup password (optional)") },
                        singleLine = true,
                        visualTransformation = if (passwordVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            TextButton(onClick = { passwordVisible = !passwordVisible }) {
                                Text(if (passwordVisible) "Hide" else "Show")
                            }
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "Encrypted backups need this same password to restore. There is no " +
                            "recovery if the password is lost.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SectionCard("Back up or restore") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { exportLauncher.launch(defaultBackupName()) },
                        enabled = !viewModel.backupBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Back up history")
                    }
                    OutlinedButton(
                        onClick = { importLauncher.launch(arrayOf("*/*")) },
                        enabled = !viewModel.backupBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Restore history")
                    }
                    if (viewModel.backupBusy) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = LocalContentColor.current,
                            )
                            Text(
                                "Working…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    viewModel.backupMessage?.let { message ->
                        CalloutBanner(message, MaterialTheme.colorScheme.primary)
                    }
                    viewModel.backupError?.let { message ->
                        CalloutBanner(message, MaterialTheme.colorScheme.error)
                    }
                }
            }

            if (password.isBlank()) {
                CalloutBanner(
                    "Without a password the file is readable by anyone who gets it: it " +
                        "contains ride times and location trails.",
                    NightDash.Warning,
                )
            } else {
                CalloutBanner(
                    "Encrypted with Argon2id + ChaCha20-Poly1305. Keep the password safe; " +
                        "the same password is needed when restoring.",
                    MaterialTheme.colorScheme.primary,
                )
            }

            Text(
                "Restore merges into this phone: synced records dedupe by scooter and " +
                    "sequence, and a ride already present is skipped. The phone still pairs " +
                    "fresh at the scooter, so a replacement phone never copies old keys.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private const val BACKUP_MIME_TYPE = "application/octet-stream"

private fun defaultBackupName(): String =
    "s1scope-backup-" +
        LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")) +
        ".s1backup"
