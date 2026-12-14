package com.s1scope.mobile.ui

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.s1scope.mobile.AppViewModel

@Composable
fun S1ScopeApp(viewModel: AppViewModel = viewModel()) {
    var screen by rememberSaveable { mutableStateOf(AppScreen.CONNECT) }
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
        )

        AppScreen.RIDE_DETAIL -> RideDetailScreen(
            viewModel = viewModel,
            onBack = { navigateBack() },
        )

        AppScreen.RELAY -> RelayScreen(
            viewModel = viewModel,
            onBack = { navigateBack() },
        )
    }
}
