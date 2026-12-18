package com.falcongreenresources.scalephone

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class Screen { Home, Settings, Pair, Demo }

class MainActivity : ComponentActivity() {
    private var screen by mutableStateOf(Screen.Home)
    /** A pairing link opened from the PC's QR code, for the Pair screen. */
    private var pairLink by mutableStateOf<PairLink?>(null)
    /** Opened from a truck alert: show the camera big. */
    private var focusCamera by mutableStateOf(false)

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        WatchService.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
        if (Store.pcs().isEmpty() && pairLink == null) screen = Screen.Pair
        setContent {
            FalconTheme {
                BackHandler(enabled = screen != Screen.Home) { screen = Screen.Home }
                when (screen) {
                    Screen.Home -> HomeScreen(
                        focusCamera = focusCamera,
                        onFocusDone = { focusCamera = false },
                        onSettings = { screen = Screen.Settings },
                        onPair = { screen = Screen.Pair },
                    )
                    Screen.Settings -> SettingsScreen(onBack = { screen = Screen.Home }, onPair = { screen = Screen.Pair }, onDemo = { screen = Screen.Demo })
                    Screen.Demo -> DemoScreen(onBack = { screen = Screen.Home })
                    Screen.Pair -> PairScreen(
                        link = pairLink,
                        onDone = { pairLink = null; screen = Screen.Home },
                        onCancel = { pairLink = null; screen = Screen.Home },
                        onDemo = { pairLink = null; screen = Screen.Demo },
                    )
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            WatchService.start(this)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onResume() {
        super.onResume()
        // Looking at the phone is seeing the alert.
        Alarm.stop(this)
    }

    private fun handle(intent: Intent?) {
        intent ?: return
        intent.dataString?.let { PairLink.parse(it) }?.let {
            pairLink = it
            screen = Screen.Pair
        }
        if (intent.getBooleanExtra(Notifier.EXTRA_OPEN_CAMERA, false)) {
            screen = Screen.Home
            focusCamera = true
        }
    }
}
