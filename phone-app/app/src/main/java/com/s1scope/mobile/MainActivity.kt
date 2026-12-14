package com.s1scope.mobile

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.s1scope.mobile.log.AppLog
import com.s1scope.mobile.ui.S1ScopeApp
import com.s1scope.mobile.ui.theme.S1ScopeTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(applicationContext)
        AppLog.i("App", "S1 Scope started")
        enableEdgeToEdge()
        setContent {
            S1ScopeTheme {
                S1ScopeApp()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        AppVisibility.isForeground = true
    }

    override fun onStop() {
        AppVisibility.isForeground = false
        super.onStop()
    }
}
