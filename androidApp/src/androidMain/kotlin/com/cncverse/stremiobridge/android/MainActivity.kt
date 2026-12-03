package com.cncverse.stremiobridge.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.core.view.WindowCompat
import com.cncverse.stremiobridge.server.BridgeRuntime
import com.cncverse.stremiobridge.repo.RepoManager
import com.cncverse.stremiobridge.state.*
import com.cncverse.stremiobridge.ui.MainScreen
import com.cncverse.stremiobridge.ui.PluginSettingsDialog
import com.cncverse.stremiobridge.plugin.GlobalPluginManager
import com.cncverse.stremiobridge.plugin.PluginLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
open class MainActivity : com.lagradost.cloudstream3.MainActivity() {

    private var serviceBound = false
    private var bridgeService: StremioForegroundService? = null
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)


    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            bridgeService = (binder as StremioForegroundService.LocalBinder).getService()
            serviceBound = true
        }
        override fun onServiceDisconnected(name: ComponentName) {
            bridgeService = null
            serviceBound = false
        }
    }

    /**
     * Android TV: the app is a headless bridge. Start the background service and
     * close immediately so no Compose UI, dialog, or toast is ever shown on the TV.
     */
    protected open fun isTvDevice(): Boolean {
        val uiMode = resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        return packageManager.hasSystemFeature("android.hardware.type.television") ||
            uiMode == Configuration.UI_MODE_TYPE_TELEVISION
    }

    override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences =
        com.cncverse.stremiobridge.plugin.PluginSettingsPrefs.wrap(
            super.getSharedPreferences(name, mode), name ?: "default"
        )

    override fun onResume() {
        super.onResume()
        com.cncverse.stremiobridge.plugin.PluginUIContext.currentActivity = this
    }

    override fun onPause() {
        super.onPause()
        if (com.cncverse.stremiobridge.plugin.PluginUIContext.currentActivity == this) {
            com.cncverse.stremiobridge.plugin.PluginUIContext.currentActivity = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (isTvDevice()) {
            setTheme(R.style.HeadlessAppTheme)
            super.onCreate(savedInstanceState)
            BridgeAutoStart.start(this)
            finish()
            return
        }

        super.onCreate(savedInstanceState)

        // Edge-to-edge display for true AMOLED experience
        WindowCompat.setDecorFitsSystemWindows(window, false)

        // Prevent crashes on the UI thread caused by missing plugin methods
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            while (true) {
                try {
                    android.os.Looper.loop()
                } catch (e: Throwable) {
                    if (e is NoSuchMethodError || e is NoClassDefFoundError || e is LinkageError) {
                        ServerState.warn("Plugin attempted to use a missing method/class on UI thread: ${e.message}")
                    } else {
                        ServerState.warn("Caught unhandled UI exception: ${e.message}")
                    }
                }
            }
        }

        // Bind to service if already running
        Intent(this, StremioForegroundService::class.java).also { intent ->
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }

        // Pre-load repo list into state (before setContent so UI sees initial data)
        RepoManager.loadSavedRepos()

        // Pre-load installed plugins so the Extensions screen is browsable before the server starts
        activityScope.launch(Dispatchers.IO) {
            if (GlobalPluginManager.loader == null) {
                GlobalPluginManager.loader = PluginLoader(applicationContext)
            }
            // Rebind plugins to this real Activity so their native settings UI works.
            // The headless boot load used an invisible AppCompatActivity context.
            BridgeRuntime.forceReloadPlugins()

            // Fetch metadata and available plugins immediately so the UI is populated
            RepoManager.refreshAllRepos()
        }

        setContent {
            val windowSizeClass = calculateWindowSizeClass(this)
            // Built-in settings dialog: some plugins' own Android dialogs do not
            // open (or cannot be navigated) on TV, so always offer these controls.
            var pluginSettings by remember { mutableStateOf<Pair<String, String>?>(null) }
            MainScreen(
                statusFlow          = ServerState.status,
                logsFlow            = ServerState.logs,
                onStart             = ::onStartPressed,
                onStop              = ::onStopPressed,
                onCopyUrl           = { url -> copyToClipboard("Stremio URL", url) },
                onCopyLogs          = { logText -> copyToClipboard("Logs", logText) },
                onOpenSettings      = { id ->
                    pluginSettings = id to (
                        RepoState.installedPlugins.value.find { it.internalName == id }?.displayName
                            ?: RepoState.availablePlugins.value.find { it.plugin.internalName == id }?.plugin?.name
                            ?: id
                        )
                },
                // The running server picks up reloaded plugins through StremioServer.loadedApis
                onInstallPlugin     = { ap -> BridgeRuntime.installPlugin(ap) },
                onUninstallPlugin   = { internalName -> BridgeRuntime.uninstallPlugin(internalName) },
                onAddRepo           = { url -> RepoManager.addRepo(url) },
                onRemoveRepo        = { url -> activityScope.launch(Dispatchers.IO) { BridgeRuntime.removeRepo(url) } },
                onRefreshRepos      = { RepoManager.refreshAllRepos() },
                windowWidthClass    = windowSizeClass.widthSizeClass,
            )
            pluginSettings?.let { (id, name) ->
                // Discover the keys a plugin already stored in its own prefs file.
                // This used to run while every plugin was loading (reading the whole
                // shared_prefs directory once per plugin); now it happens on demand.
                LaunchedEffect(id) {
                    withContext(Dispatchers.IO) {
                        com.cncverse.stremiobridge.plugin.PluginSettingsPrefs.scanExistingForAll(
                            applicationContext,
                            RepoState.installedPlugins.value.map { it.internalName },
                        )
                    }
                }
                PluginSettingsDialog(
                    pluginInternalName = id,
                    pluginDisplayName = name,
                    onDismiss = { pluginSettings = null },
                    onOpenNativeSettings = {
                        com.cncverse.stremiobridge.plugin.PluginUIContext.currentActivity = this@MainActivity
                        GlobalPluginManager.loader?.openPluginSettings(id, this@MainActivity)
                    },
                )
            }
        }
    }

    private fun onStartPressed() {
        if (ServerState.status.value is ServerStatus.Running) return
        startBridgeService()
    }

    private fun onStopPressed() {
        bridgeService?.stopServer()
        stopService(Intent(this, StremioForegroundService::class.java))
        if (ServerState.status.value !is ServerStatus.Stopped) BridgeRuntime.stopBridge()
    }

    private fun startBridgeService() {
        com.cncverse.stremiobridge.plugin.PluginUIContext.currentActivity = this
        val intent = Intent(this, StremioForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun copyToClipboard(label: String, text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
        Toast.makeText(this, "Copied!", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
    }

    private fun isSubscribed(): Boolean {
        val settings = com.cncverse.stremiobridge.repo.loadExtensionSettings()
        val mode = settings["KEY_MODE"]
        val token = settings["KEY_LICENSE_TOKEN"]
        val expiresAt = settings["KEY_EXPIRES_AT"]?.toLongOrNull() ?: 0L
        val nowSeconds = System.currentTimeMillis() / 1000
        return mode == "subscription" && token != null && (expiresAt == 0L || nowSeconds < expiresAt)
    }

    private fun shouldBlockIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.action == Intent.ACTION_VIEW && isSubscribed()) {
            val url = intent.dataString ?: return false
            if (url.contains("omg10.com")) {
                ServerState.info("Blocked ad URL via subscription")
                return true
            }
        }
        return false
    }

    override fun startActivity(intent: Intent?) {
        if (shouldBlockIntent(intent)) return
        super.startActivity(intent)
    }

    override fun startActivity(intent: Intent?, options: Bundle?) {
        if (shouldBlockIntent(intent)) return
        super.startActivity(intent, options)
    }
}
