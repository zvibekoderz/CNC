package com.cncverse.stremiobridge.android

/**
 * Explicit TV launcher entry for the full settings UI.
 * The normal app icon stays headless; this one always shows the Compose UI.
 */
class UiLauncherActivity : MainActivity() {
    override fun isTvDevice(): Boolean = false
}
