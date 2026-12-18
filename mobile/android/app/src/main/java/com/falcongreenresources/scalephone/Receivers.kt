package com.falcongreenresources.scalephone

import android.app.Application
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Notifier.channels(this)
        // The weight as it changes while the app is on screen; only alerts and
        // a heartbeat while it is not, to spare the battery.
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { Live.visible.value = true }
            override fun onStop(owner: LifecycleOwner) { Live.visible.value = false }
        })
    }
}

/** Watching again after the phone restarts, or the app is updated. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Store.init(context)
            if (Store.pcs().isNotEmpty()) WatchService.start(context)
        }
    }
}

/** "Got it", or the truck alert swiped away: stop ringing. */
class AlertActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == STOP) {
            Alarm.stop(context)
            val id = intent.getIntExtra("id", 0)
            if (id != 0) context.getSystemService(NotificationManager::class.java).cancel(id)
        }
    }

    companion object {
        const val STOP = "com.falcongreenresources.scalephone.STOP"
    }
}
