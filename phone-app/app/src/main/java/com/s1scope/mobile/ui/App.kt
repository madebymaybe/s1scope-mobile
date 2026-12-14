package com.s1scope.mobile.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.s1scope.mobile.AppViewModel

enum class AppScreen { CONNECT, TELEMETRY, HISTORY, RIDE_DETAIL, RELAY }

@Composable
fun S1ScopeApp(viewModel: AppViewModel = viewModel()) {
    var screen by rememberSaveable { mutableStateOf(AppScreen.CONNECT) }

    // Connecting enters the live screen; losing the connection returns to it.
    LaunchedEffect(viewModel.isConnected) {
        if (viewModel.isConnected) {
            if (screen == AppScreen.CONNECT) screen = AppScreen.TELEMETRY
        } else if (screen == AppScreen.TELEMETRY) {
            screen = AppScreen.CONNECT
        }
    }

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
            onBack = {
                screen = if (viewModel.isConnected) AppScreen.TELEMETRY else AppScreen.CONNECT
            },
            onOpenRide = { ride ->
                viewModel.openRide(ride)
                screen = AppScreen.RIDE_DETAIL
            },
        )

        AppScreen.RIDE_DETAIL -> RideDetailScreen(
            viewModel = viewModel,
            onBack = {
                viewModel.closeRideDetail()
                screen = AppScreen.HISTORY
            },
        )

        AppScreen.RELAY -> RelayScreen(
            viewModel = viewModel,
            onBack = { screen = AppScreen.CONNECT },
        )
    }
}
