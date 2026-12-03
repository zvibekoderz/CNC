package com.cncverse.stremiobridge.android

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.cncverse.stremiobridge.state.ServerState
import java.util.concurrent.atomic.AtomicBoolean

/** Starts the bridge service without any UI prompt or permission request. */
object BridgeAutoStart {
    /**
     * The application, the boot receiver and the service itself can all ask for the
     * bridge to start. Only the first request per process is forwarded: the extra
     * starts used to race with the first one (the second start saw "starting" and was
     * dropped, but it still woke the service).
     */
    private val startRequested = AtomicBoolean(false)

    fun start(context: Context) {
        if (!startRequested.compareAndSet(false, true)) {
            ServerState.info("Bridge start already requested in this process")
            return
        }
        val intent = Intent(context, StremioForegroundService::class.java)
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (e: Exception) {
            // Background-start restrictions can block FGS launches from some contexts.
            // Allow a later retry (the next activity launch or boot broadcast).
            startRequested.set(false)
            ServerState.warn("Background server auto-start failed: ${e.message}")
        }
    }
}
