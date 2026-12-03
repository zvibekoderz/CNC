package com.cncverse.stremiobridge.android

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.cncverse.stremiobridge.state.ServerState

/** Starts the bridge service without any UI prompt or permission request. */
object BridgeAutoStart {
    fun start(context: Context) {
        val intent = Intent(context, StremioForegroundService::class.java)
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (e: Exception) {
            // Background-start restrictions can block FGS launches from some contexts.
            // The next activity launch or boot broadcast will retry.
            ServerState.warn("Background server auto-start failed: ${e.message}")
        }
    }
}
