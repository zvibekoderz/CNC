package com.lagradost.cloudstream3

import android.content.Context
import com.cncverse.stremiobridge.plugin.PluginCallContext
import com.cncverse.stremiobridge.repo.AndroidContextHolder
import com.cncverse.stremiobridge.repo.loadExtensionSettings
import com.cncverse.stremiobridge.repo.saveExtensionSettings
import com.cncverse.stremiobridge.settings.PluginSettingsSchemaRegistry

class CloudStreamApp {
    companion object {
        @PublishedApi
        internal var inMemorySettings: MutableMap<String, String>? = null

        /**
         * Settings map wrapped in a discovery hook: every getKey/setKey call made
         * by plugin bytecode registers its key, which is what the built-in
         * Settings dialog renders on Android TV.
         */
        @PublishedApi
        internal fun getSettings(): MutableMap<String, String> {
            inMemorySettings?.let { return it }
            synchronized(this) {
                return inMemorySettings ?: SettingsHookMap().also { map ->
                    map.putAll(loadExtensionSettings())
                    inMemorySettings = map
                }
            }
        }

        private class SettingsHookMap : java.util.concurrent.ConcurrentHashMap<String, String>() {
            override fun get(key: String): String? {
                if (PluginCallContext.suppressSettingsHook.get() != true) {
                    PluginCallContext.getCallingPluginName()?.let { caller ->
                        PluginSettingsSchemaRegistry.register(caller, key, "String", null, storageKey = key)
                    }
                }
                return super.get(key)
            }
        }

        @PublishedApi
        internal fun registerSchemaKey(path: String, value: Any?) {
            val pluginName = PluginCallContext.getCallingPluginName() ?: return
            val type = when (value) {
                is Boolean -> "Boolean"
                is Int -> "Int"
                is Long -> "Long"
                is Float -> "Float"
                is Set<*> -> "StringSet"
                else -> "String"
            }
            PluginSettingsSchemaRegistry.register(pluginName, path, type, value, storageKey = path)
        }

        inline fun <reified T> getKey(path: String): T? {
            registerSchemaKey(path, null)
            val strValue = getSettings()[path] ?: return null
            return when (T::class) {
                String::class -> strValue as T
                Int::class -> strValue.toIntOrNull() as? T
                Boolean::class -> strValue.toBooleanStrictOrNull() as? T
                Float::class -> strValue.toFloatOrNull() as? T
                Long::class -> strValue.toLongOrNull() as? T
                Double::class -> strValue.toDoubleOrNull() as? T
                else -> null
            }
        }

        fun setKey(path: String, value: Any?) {
            registerSchemaKey(path, value)
            val settings = getSettings()
            if (value == null) {
                settings.remove(path)
            } else {
                settings[path] = value.toString()
            }
            saveExtensionSettings(settings)
        }

        fun getContext(): Context? = AndroidContextHolder.appContext
    }
}
