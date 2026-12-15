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
    var screen by rememberSaveable { mutableStateOf(AppScreen.CONNECT) }

    // Android 13+: the ongoing ride notification needs POST_NOTIFICATIONS.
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
    val backDestination = backTarget(screen, viewModel.isConnected)

    // Connecting enters the live screen; losing the connection returns to it.
    LaunchedEffect(viewModel.isConnected) {
        if (viewModel.isConnected) {
            if (screen == AppScreen.CONNECT) screen = AppScreen.TELEMETRY
        } else if (screen == AppScreen.TELEMETRY) {
            screen = AppScreen.CONNECT
        }
    }

    // One back path for the hardware/system button and the on-screen Back
    // buttons, driven by the same state machine. At home the handler is
    // disabled so the system closes the app.
    fun navigateBack() {
        if (screen == AppScreen.RIDE_DETAIL) viewModel.closeRideDetail()
        if (screen == AppScreen.SYNCED_DETAIL) viewModel.closeSyncedDetail()
        screen = backTarget(screen, viewModel.isConnected) ?: return
    }

    BackHandler(enabled = backDestination != null) { navigateBack() }

    when (screen) {
        AppScreen.CONNECT -> ConnectionScreen(
            viewModel = viewModel,
            onHistory = { screen = AppScreen.HISTORY },
            onRelay = { screen = AppScreen.RELAY },
        )

        AppScreen.TELEMETRY -> TelemetryScreen(
            viewModel = viewModel,
            onHistory = { screen = AppScreen.HISTORY },
        )

        AppScreen.HISTORY -> HistoryScreen(
            viewModel = viewModel,
            onBack = { navigateBack() },
            onOpenRide = { ride ->
                viewModel.openRide(ride)
                screen = AppScreen.RIDE_DETAIL
            },
            onOpenSynced = { entry ->
                viewModel.openSyncedHistory(entry.summary)
                screen = AppScreen.SYNCED_DETAIL
            },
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
    }
}
