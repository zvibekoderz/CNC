package com.cncverse.stremiobridge.plugin

import java.util.concurrent.ConcurrentHashMap

/**
 * Android counterpart of the desktop call-context: maps plugin classes to the
 * plugin that loaded them so CloudStreamApp.get/setKey can register settings
 * schemas for the built-in settings dialog.
 *
 * Android has no java.lang.StackWalker, so attribution uses the stack trace's
 * class names and a package prefix registered when each plugin is loaded.
 */
object PluginCallContext {
    private val prefixes = ConcurrentHashMap<String, String>()
    private val classLoaders = ConcurrentHashMap<ClassLoader, String>()
    private val resolvedClasses = ConcurrentHashMap<String, String?>()

    /** Guard against the settings hook registering duplicate "String" schemas. */
    val suppressSettingsHook: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

    private val loadPluginName: ThreadLocal<String?> = ThreadLocal()

    /** Marks the plugin currently being loaded on this thread. */
    fun beginLoad(pluginInternalName: String) {
        loadPluginName.set(pluginInternalName)
    }

    fun endLoad() {
        loadPluginName.remove()
    }

    fun currentLoadPluginName(): String? = loadPluginName.get()

    fun register(pluginInternalName: String, pluginClassName: String?, loader: ClassLoader? = null) {
        val className = pluginClassName?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val prefix = if ('.' in className) className.substringBeforeLast('.') + "." else className
        prefixes[prefix] = pluginInternalName
        if (loader != null) {
            classLoaders[loader] = pluginInternalName
            resolvedClasses.clear()
        }
    }

    fun getCallingPluginName(): String? {
        currentLoadPluginName()?.let { return it }
        val trace = Thread.currentThread().stackTrace
        for (frame in trace) {
            val name = frame.className
            val byLoader = resolvedClasses.getOrPut(name) {
                classLoaders.entries.firstOrNull { (loader, _) ->
                    runCatching { Class.forName(name, false, loader).classLoader === loader }.getOrDefault(false)
                }?.value
            }
            if (byLoader != null) return byLoader
        }
        for (frame in trace) {
            val name = frame.className
            for ((prefix, plugin) in prefixes) {
                if (name.startsWith(prefix)) return plugin
            }
        }
        return null
    }
}
