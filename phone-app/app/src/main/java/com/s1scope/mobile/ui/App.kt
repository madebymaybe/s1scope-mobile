package com.s1scope.mobile.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.s1scope.mobile.AppViewModel

@Composable
fun S1ScopeApp(viewModel: AppViewModel = viewModel()) {
    // First run: only the setup menu. Once a scooter has been paired, the
    // app opens on the home screen until the scooter is unpaired again.
    var setupComplete by rememberSaveable {
        mutableStateOf(viewModel.setupComplete)
    }
    var screen by rememberSaveable {
        mutableStateOf(
            if (viewModel.setupComplete) {
                initialScreen(viewModel.startupDecision)
            } else {
                AppScreen.CONNECT
            }
        )
    }

    // Android 13+: the active-ride notification needs POST_NOTIFICATIONS.
    // Denying it does not stop the foreground service, it only hides the
    // notification, so this is asked once and never blocks connecting.
    val context = LocalContext.current
    val requestNotifications = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val backDestination = if (screen == AppScreen.CONNECT) {
        connectionBackTarget(setupComplete)
    } else {
        backTarget(
            screen,
            viewModel.isConnected,
            hasConfiguredSession = viewModel.hasConfiguredSession,
            explicitlyDisconnected = viewModel.explicitlyDisconnected || !setupComplete,
        )
    }

    // Connecting (including a successful startup auto-reconnect) enters the
    // live screen. Losing the LAN connection returns to the form only with
    // no configured home session: a startup auto-reconnect in flight holds
    // the optimistic telemetry landing, and a configured user who is away
    // from the scooter network (cellular) stays on telemetry showing
    // last-known values plus the relay-sync state. An explicit disconnect
    // always returns to the form. See screenAfterConnectionChange.
    LaunchedEffect(
        viewModel.isConnected,
        viewModel.isAutoConnecting,
        viewModel.hasConfiguredSession,
        viewModel.explicitlyDisconnected,
    ) {
        if (!setupComplete) return@LaunchedEffect
        screen = screenAfterConnectionChange(
            current = screen,
            isConnected = viewModel.isConnected,
            isAutoConnecting = viewModel.isAutoConnecting,
            hasConfiguredSession = viewModel.hasConfiguredSession,
            explicitlyDisconnected = viewModel.explicitlyDisconnected,
        )
    }

    // A real connection completes the first-run setup and moves to home.
    LaunchedEffect(viewModel.isConnected) {
        if (viewModel.isConnected && viewModel.setupComplete && !setupComplete) {
            setupComplete = true
            screen = AppScreen.TELEMETRY
        }
    }

    // One back path for the hardware/system button and the on-screen Back
    // buttons, driven by the same state machine. At home the handler is
    // disabled so the system closes the app.
    fun navigateBack() {
        if (screen == AppScreen.RIDE_DETAIL) viewModel.closeRideDetail()
        if (screen == AppScreen.SYNCED_DETAIL) viewModel.closeSyncedDetail()
        val destination = if (screen == AppScreen.CONNECT) {
            connectionBackTarget(setupComplete)
        } else {
            backTarget(
                screen,
                viewModel.isConnected,
                hasConfiguredSession = viewModel.hasConfiguredSession,
                explicitlyDisconnected = viewModel.explicitlyDisconnected,
            )
        }
        screen = destination ?: return
    }

    BackHandler(enabled = backDestination != null) { navigateBack() }

    when (screen) {
        AppScreen.CONNECT -> ConnectionScreen(
            viewModel = viewModel,
            onRelay = { screen = AppScreen.RELAY },
            onBackup = { screen = AppScreen.BACKUP },
            // A first-time setup has nowhere to go back to; once configured,
            // the home screen's settings entry reopens this form.
            onBack = if (setupComplete) {
                { screen = AppScreen.TELEMETRY }
            } else {
                null
            },
            onUnpaired = { setupComplete = false },
        )

        AppScreen.TELEMETRY -> TelemetryScreen(
            viewModel = viewModel,
            onHistory = { screen = AppScreen.HISTORY },
            onSettings = { screen = AppScreen.CONNECT },
        )

        AppScreen.HISTORY -> HistoryScreen(
            viewModel = viewModel,
            onBack = { navigateBack() },
            onOpenCharging = { screen = AppScreen.CHARGE_HISTORY },
            onOpenRide = { ride ->
                viewModel.openRide(ride)
                screen = AppScreen.RIDE_DETAIL
            },
            onOpenSynced = { entry ->
                viewModel.openSyncedHistory(entry.summary)
                screen = AppScreen.SYNCED_DETAIL
            },
        )

        AppScreen.CHARGE_HISTORY -> ChargeHistoryScreen(
            viewModel = viewModel,
            onBack = { navigateBack() },
        )

        AppScreen.RIDE_DETAIL -> RideDetailScreen(
            viewModel = viewModel,
            onBack = { navigateBack() },
        )

        AppScreen.SYNCED_DETAIL -> SyncedDetailScreen(
            viewModel = viewModel,
            onBack = { navigateBack() },
        )

        AppScreen.RELAY -> RelayScreen(
            viewModel = viewModel,
            onBack = { navigateBack() },
        )

        AppScreen.BACKUP -> BackupRestoreScreen(
            viewModel = viewModel,
            onBack = { navigateBack() },
        )
    }
}
