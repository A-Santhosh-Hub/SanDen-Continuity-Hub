package com.sanden.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Restarts SanDen's always-on background Hub after device reboot or app update
 * when the user has Background Running enabled.
 */
class MeshBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val prefs = context.getSharedPreferences("sanden_prefs", Context.MODE_PRIVATE)
            // FIX (A-C4): opt-in only — the LAN server must not start after boot unless enabled.
            val enabled = prefs.getBoolean("background_hub_enabled", false)
            // FIX (A-B2): Android 15+ forbids starting a dataSync foreground service from
            // BOOT_COMPLETED (it would crash). The hub starts when the user opens the app.
            if (action == Intent.ACTION_BOOT_COMPLETED && Build.VERSION.SDK_INT >= 35) return
            if (enabled) {
                MeshBackgroundService.start(context)
            }
        }
    }
}
