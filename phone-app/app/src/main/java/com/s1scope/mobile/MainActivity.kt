package com.s1scope.mobile

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.s1scope.mobile.log.AppLog
import com.s1scope.mobile.service.RideSessionController
import com.s1scope.mobile.ui.S1ScopeApp
import com.s1scope.mobile.ui.theme.S1ScopeTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(applicationContext)
        AppLog.i("App", "S1Scope Mobile started")
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent {
            S1ScopeTheme {
                S1ScopeApp()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        AppVisibility.isForeground = true
        // Resume in-process polling for live telemetry; the foreground
        // service is promoted only if a local ride is active.
        RideSessionController.get(this).onAppForegrounded()
    }

    override fun onStop() {
        AppVisibility.isForeground = false
        // Backgrounded: an active ride keeps recording under the foreground
        // service; idle, polling pauses (the scooter cache + relay/local
        // sync carry rides driven meanwhile) and no service remains.
        RideSessionController.get(this).onAppBackgrounded()
        super.onStop()
    }
}
