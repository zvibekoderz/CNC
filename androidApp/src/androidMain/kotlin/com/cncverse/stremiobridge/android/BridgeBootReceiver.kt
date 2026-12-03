package com.cncverse.stremiobridge.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Brings the bridge back automatically after boot, app updates, and OEM quick boot events. */
class BridgeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON" -> BridgeAutoStart.start(context.applicationContext)
        }
    }
}
