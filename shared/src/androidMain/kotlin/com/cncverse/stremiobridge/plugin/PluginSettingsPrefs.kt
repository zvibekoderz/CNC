package com.cncverse.stremiobridge.plugin

import android.content.Context
import android.content.SharedPreferences
import com.cncverse.stremiobridge.repo.AndroidContextHolder
import com.cncverse.stremiobridge.settings.PluginSettingsSchemaRegistry
import java.io.File

/**
 * Bridges plugins that read settings with android.content.SharedPreferences
 * (Clown IPTV, CNCVerse, MovieBox, …) into the same runtime schema registry used
 * by CloudStreamApp.getKey/setKey plugins.
 *
 * Values stay in the plugin's own SharedPreferences file, so the plugin's
 * provider sees exactly what the built-in settings dialog saves.
 */
object PluginSettingsPrefs {
    const val STORAGE_PREFIX = "pref:"

    fun storageKey(prefName: String, key: String): String = "$STORAGE_PREFIX$prefName:$key"

    fun isPrefStorageKey(key: String): Boolean = key.startsWith(STORAGE_PREFIX)

    fun read(key: String): String? {
        val (prefName, prefKey) = split(key) ?: return null
        val all = prefs(prefName).all
        return all[prefKey]?.toString()
    }

    fun write(key: String, value: String?) {
        val (prefName, prefKey) = split(key) ?: return
        val editor = prefs(prefName).edit()
        when (val existing = prefs(prefName).all[prefKey]) {
            is Boolean -> editor.putBoolean(prefKey, value?.toBooleanStrictOrNull() ?: false)
            is Int -> editor.putInt(prefKey, value?.toIntOrNull() ?: 0)
            is Long -> editor.putLong(prefKey, value?.toLongOrNull() ?: 0L)
            is Float -> editor.putFloat(prefKey, value?.toFloatOrNull() ?: 0f)
            is Set<*> -> @Suppress("UNCHECKED_CAST") editor.putStringSet(
                prefKey, value?.let { setOf(it) } ?: emptySet()
            ) as SharedPreferences.Editor
            else -> editor.putString(prefKey, value)
        }
        editor.apply()
    }

    /** Wraps getSharedPreferences while a plugin is loading so every key it touches is discovered. */
    fun wrap(delegate: SharedPreferences, prefName: String): SharedPreferences {
        val plugin = PluginCallContext.currentLoadPluginName() ?: return delegate
        return HookedSharedPreferences(delegate, plugin, prefName)
    }

    /**
     * Registers keys already stored in this plugin's preference file. Some
     * plugins (e.g. Clown IPTV) only read a key from their settings dialog, so
     * they would otherwise show "No settings discovered yet".
     *
     * This is deliberately NOT part of the plugin load path: it reads the whole
     * shared_prefs directory, and doing it once per plugin at boot meant reading
     * every preference file 55 times before the bridge could answer a request.
     * Call [scanExistingForAll] when the settings UI is opened instead.
     */
    fun scanExisting(context: Context, pluginInternalName: String) {
        scanExistingForAll(context, listOf(pluginInternalName))
    }

    /**
     * One pass over the app's shared_prefs directory that registers the stored keys
     * of every given plugin.
     */
    fun scanExistingForAll(context: Context, pluginInternalNames: Collection<String>) {
        val plugins = pluginInternalNames
            .map { it to normalize(it) }
            .filter { it.second.length >= 3 }
        if (plugins.isEmpty()) return
        val dir = File(context.applicationInfo.dataDir, "shared_prefs")
        val files = runCatching { dir.listFiles() }.getOrNull() ?: return
        val entryPattern = Regex("<(boolean|string|long|int|float|set)\\s+name=\"([^\"]+)\"")
        files.forEach { file ->
            if (!file.name.endsWith(".xml")) return@forEach
            val prefName = file.name.removeSuffix(".xml")
            val normalizedPref = normalize(prefName)
            if (normalizedPref.length < 3) return@forEach
            val matched = plugins.filter { (_, normalizedPlugin) ->
                normalizedPlugin.contains(normalizedPref) || normalizedPref.contains(normalizedPlugin)
            }
            if (matched.isEmpty()) return@forEach
            val xml = runCatching { file.readText() }.getOrNull() ?: return@forEach
            entryPattern.findAll(xml).forEach { match ->
                val type = when (match.groupValues[1].lowercase()) {
                    "boolean" -> "Boolean"
                    "int" -> "Int"
                    "long" -> "Long"
                    "float" -> "Float"
                    "set" -> "StringSet"
                    else -> "String"
                }
                val key = match.groupValues[2]
                matched.forEach { (pluginName, _) ->
                    PluginSettingsSchemaRegistry.register(
                        pluginName, key, type, null, storageKey(prefName, key)
                    )
                }
            }
        }
    }

    private fun prefs(prefName: String): SharedPreferences =
        AndroidContextHolder.appContext.getSharedPreferences(prefName, Context.MODE_PRIVATE)

    private fun split(key: String): Pair<String, String>? {
        if (!isPrefStorageKey(key)) return null
        val rest = key.removePrefix(STORAGE_PREFIX)
        val index = rest.indexOf(':')
        if (index < 1 || index == rest.length - 1) return null
        return rest.substring(0, index) to rest.substring(index + 1)
    }

    private fun normalize(s: String): String = s.filter { it.isLetterOrDigit() }.lowercase()
}

private class HookedSharedPreferences(
    private val delegate: SharedPreferences,
    private val pluginName: String,
    private val prefName: String,
) : SharedPreferences by delegate {

    private fun register(key: String, type: String, defaultValue: Any?) {
        PluginSettingsSchemaRegistry.register(
            pluginName, key, type, defaultValue, PluginSettingsPrefs.storageKey(prefName, key)
        )
    }

    override fun getAll(): Map<String, *> {
        delegate.all.keys.forEach { register(it, "String", null) }
        return delegate.all
    }

    override fun getString(key: String?, defValue: String?): String? {
        if (key != null) register(key, "String", defValue)
        return delegate.getString(key, defValue)
    }

    override fun getStringSet(key: String?, defValue: MutableSet<String>?): MutableSet<String>? {
        if (key != null) register(key, "StringSet", defValue)
        return delegate.getStringSet(key, defValue)
    }

    override fun getInt(key: String?, defValue: Int): Int {
        if (key != null) register(key, "Int", defValue)
        return delegate.getInt(key, defValue)
    }

    override fun getLong(key: String?, defValue: Long): Long {
        if (key != null) register(key, "Long", defValue)
        return delegate.getLong(key, defValue)
    }

    override fun getFloat(key: String?, defValue: Float): Float {
        if (key != null) register(key, "Float", defValue)
        return delegate.getFloat(key, defValue)
    }

    override fun getBoolean(key: String?, defValue: Boolean): Boolean {
        if (key != null) register(key, "Boolean", defValue)
        return delegate.getBoolean(key, defValue)
    }

    override fun contains(key: String?): Boolean {
        if (key != null) register(key, "String", null)
        return delegate.contains(key)
    }

    override fun edit(): SharedPreferences.Editor = HookedEditor(delegate.edit(), pluginName, prefName)

    private class HookedEditor(
        private val delegate: SharedPreferences.Editor,
        private val pluginName: String,
        private val prefName: String,
    ) : SharedPreferences.Editor by delegate {

        private fun register(key: String, type: String, value: Any?) {
            PluginSettingsSchemaRegistry.register(
                pluginName, key, type, value, PluginSettingsPrefs.storageKey(prefName, key)
            )
        }

        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
            if (key != null) register(key, "String", value)
            return delegate.putString(key, value)
        }

        override fun putStringSet(key: String?, value: MutableSet<String>?): SharedPreferences.Editor {
            if (key != null) register(key, "StringSet", value)
            return delegate.putStringSet(key, value)
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
            if (key != null) register(key, "Int", value)
            return delegate.putInt(key, value)
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
            if (key != null) register(key, "Long", value)
            return delegate.putLong(key, value)
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
            if (key != null) register(key, "Float", value)
            return delegate.putFloat(key, value)
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
            if (key != null) register(key, "Boolean", value)
            return delegate.putBoolean(key, value)
        }
    }
}
