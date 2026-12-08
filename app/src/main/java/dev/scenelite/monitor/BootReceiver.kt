package dev.scenelite.monitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Prefs.autoStart(context)) {
            try { MonitorService.start(context) } catch (_: Exception) {}
        }
    }
}
