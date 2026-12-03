package com.cncverse.stremiobridge.repo

import com.cncverse.stremiobridge.model.SitePlugin
import com.cncverse.stremiobridge.state.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val installedJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/**
 * Handles install/uninstall/update of individual plugins.
 * Installed plugin metadata is persisted as installed_plugins.json in the cache dir.
 */
object PluginInstaller {

    /** Bounds parallel downloads so a big repo doesn't saturate the TV's network/CPU. */
    private val downloadSemaphore = Semaphore(4)

    private fun installedFile(cacheDir: String) =
        File(cacheDir, "installed_plugins.json")

    private fun installedFrom(ap: AvailablePlugin, file: File): InstalledPlugin {
        val plugin = ap.plugin
        return InstalledPlugin(
            internalName = plugin.internalName,
            displayName  = plugin.name,
            version      = plugin.version,
            fileHash     = plugin.fileHash,
            repoUrl      = ap.repoEntry.url,
            localPath    = file.absolutePath,
            iconUrl      = plugin.iconUrl,
            tvTypes      = plugin.tvTypes ?: emptyList(),
            language     = plugin.language,
            authors      = plugin.authors,
            description  = plugin.description,
        )
    }

    /** Load persisted installed plugin list from disk. */
    fun loadInstalledPlugins(cacheDir: String): List<InstalledPlugin> {
        val f = installedFile(cacheDir)
        if (!f.exists()) return emptyList()
        return try {
            installedJson.decodeFromString<List<InstalledPlugin>>(f.readText())
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Persist the current installed plugin list to disk. */
    private fun saveInstalledPlugins(cacheDir: String) {
        try {
            installedFile(cacheDir).writeText(
                installedJson.encodeToString(RepoState.installedPlugins.value)
            )
        } catch (_: Exception) {}
    }

    /** Install a plugin: download its .cs3 file and mark it as installed. */
    suspend fun installPlugin(ap: AvailablePlugin, cacheDir: String): Boolean {
        val plugin = ap.plugin
        RepoState.setInstallState(plugin.internalName, PluginInstallState.Installing("Downloading…"))
        ServerState.info("Installing '${plugin.name}'…")

        val file = PluginRepository.downloadPlugin(plugin, cacheDir, fileBaseFor(plugin.internalName, ap.repoEntry.url))
        return if (file != null) {
            RepoState.markInstalled(installedFrom(ap, file))
            saveInstalledPlugins(cacheDir)
            ServerState.info("Installed '${plugin.name}' v${plugin.version}")
            true
        } else {
            RepoState.setInstallState(plugin.internalName, PluginInstallState.Failed("Download failed"))
            false
        }
    }

    /** Uninstall a plugin: remove the .cs3 file (and its converted jars) from disk and clear install record. */
    suspend fun uninstallPlugin(internalName: String, cacheDir: String) = withContext(Dispatchers.IO) {
        val inst = RepoState.installedPlugins.value.find { it.internalName == internalName }
            ?: loadInstalledPlugins(cacheDir).find { it.internalName == internalName }
        deletePluginFiles(cacheDir, internalName, inst?.localPath,
            keep = RepoState.installedPlugins.value.filter { it.internalName != internalName })
        RepoState.markUninstalled(internalName)
        saveInstalledPlugins(cacheDir)
        ServerState.info("Uninstalled '$internalName'")
    }

    /** Matches the dex2jar outputs the desktop loader writes next to a .cs3 (`<base>-jvm5.jar`). */
    private val convertedJarSuffix = Regex("-jvm\\d+\\.jar$")

    private fun sanitizeName(internalName: String) =
        internalName.replace(Regex("[^A-Za-z0-9._-]"), "_").lowercase()

    /** Base file name shared by a plugin's .cs3, its temp .dex and its converted -jvmN.jar files. */
    private fun pluginFileBase(fileName: String): String = when {
        fileName.endsWith(".cs3") -> fileName.removeSuffix(".cs3")
        fileName.endsWith(".dex") -> fileName.removeSuffix(".dex")
        // Cached plugin manifest (written next to the .cs3 by the Android loader).
        fileName.endsWith(".manifest.json") -> fileName.removeSuffix(".manifest.json")
        convertedJarSuffix.containsMatchIn(fileName) -> fileName.replace(convertedJarSuffix, "")
        else -> fileName
    }

    /**
     * Deletes the .cs3 and every derived artifact (.dex, -jvmN.jar) for one plugin. Files that
     * a plugin in [keep] still uses stay ("Reanime" and "ReAnime" from two repos both map to
     * reanime.cs3 in older installs).
     */
    private fun deletePluginFiles(cacheDir: String, internalName: String, localPath: String?, keep: List<InstalledPlugin> = emptyList()) {
        val dir = File(cacheDir, "plugins")
        if (!dir.exists()) return
        val kept = keep.map { File(it.localPath).nameWithoutExtension }.toSet()
        val bases = buildSet {
            val s = sanitizeName(internalName).trim()
            if (s.isNotBlank()) add(s)
            localPath?.let {
                val n = File(it).nameWithoutExtension.trim()
                if (n.isNotBlank()) add(n)
            }
        } - kept
        if (bases.isEmpty()) return
        localPath?.let {
            val f = File(it)
            if (f.exists() && f.isFile && f.nameWithoutExtension in bases) f.delete()
        }
        dir.listFiles()?.forEach { f ->
            if (f.isFile && pluginFileBase(f.name) in bases) f.delete()
        }
    }

    /**
     * Removes every installed plugin that came from [repoUrl]: deletes the
     * .cs3 + converted jars from disk and persists the updated install list.
     * Reads the on-disk list too, so records already dropped from memory are
     * still cleaned up. Returns the removed internal names.
     */
    fun removePluginsForRepo(repoUrl: String, cacheDir: String): List<String> {
        val candidates = (RepoState.installedPlugins.value + loadInstalledPlugins(cacheDir))
            .filter { it.repoUrl == repoUrl }
            .distinctBy { it.internalName }
        // Persist from the on-disk list minus the removed repo so nothing else is lost
        val remaining = loadInstalledPlugins(cacheDir).filter { it.repoUrl != repoUrl }
        candidates.forEach { inst ->
            deletePluginFiles(cacheDir, inst.internalName, inst.localPath, keep = remaining)
            RepoState.markUninstalled(inst.internalName)
        }
        RepoState.setInstalledPlugins(RepoState.installedPlugins.value.filter { it.repoUrl != repoUrl })
        writeInstalled(cacheDir, remaining)
        if (candidates.isNotEmpty()) {
            ServerState.info("Removed ${candidates.size} extension(s) from deleted repo $repoUrl")
        }
        return candidates.map { it.internalName }
    }

    private fun normalizeRepoUrl(url: String): String =
        url.trim().lowercase().removeSuffix("/")
            .replace("/refs/heads/", "/")

    /**
     * Startup cleanup: uninstalls extensions whose repo is no longer in
     * [repoUrls] and deletes plugin files (.cs3 / -jvmN.jar / .dex) that no
     * installed record references. Skipped when [repoUrls] is empty so a
     * failed repo-list load can never wipe every extension.
     * Returns the internal names that were uninstalled.
     */
    fun pruneOrphans(cacheDir: String, repoUrls: Collection<String>): List<String> {
        if (repoUrls.isEmpty()) return emptyList()
        val normalizedKnown = repoUrls.map { normalizeRepoUrl(it) }.toSet()
        val installed = loadInstalledPlugins(cacheDir)
        val (keep, orphaned) = installed.partition { normalizeRepoUrl(it.repoUrl) in normalizedKnown }
        orphaned.forEach { deletePluginFiles(cacheDir, it.internalName, it.localPath, keep) }
        if (orphaned.isNotEmpty()) {
            writeInstalled(cacheDir, keep)
            RepoState.setInstalledPlugins(RepoState.installedPlugins.value.filter { normalizeRepoUrl(it.repoUrl) in normalizedKnown })
            orphaned.forEach { RepoState.setInstallState(it.internalName, PluginInstallState.NotInstalled) }
            ServerState.info("Removed ${orphaned.size} extension(s) whose repo was deleted: " +
                orphaned.joinToString { it.displayName })
        }

        val referenced = keep.flatMap { listOf(sanitizeName(it.internalName), File(it.localPath).nameWithoutExtension) }.toSet()
        var strayFiles = 0
        File(cacheDir, "plugins").listFiles()?.forEach { f ->
            if (f.isFile && pluginFileBase(f.name) !in referenced && f.delete()) strayFiles++
        }
        if (strayFiles > 0) ServerState.info("Deleted $strayFiles orphaned plugin file(s)")
        return orphaned.map { it.internalName }
    }

    /** Short, stable tag for a repo, used to tell apart files of plugins whose names collide. */
    private fun repoTag(repoUrl: String): String =
        PluginRepository.sha256Bytes(normalizeRepoUrl(repoUrl).toByteArray()).removePrefix("sha256-").take(8)

    /**
     * File name (without ".cs3") for a plugin from [repoUrl]: the one it already has, else its
     * lower-cased name, else that name plus a repo tag when another installed plugin uses it.
     */
    private fun fileBaseFor(internalName: String, repoUrl: String): String {
        val installed = RepoState.installedPlugins.value
        val isSelf = { p: InstalledPlugin ->
            p.internalName == internalName && normalizeRepoUrl(p.repoUrl) == normalizeRepoUrl(repoUrl)
        }
        val taken = installed.filterNot(isSelf).map { File(it.localPath).nameWithoutExtension }.toSet()
        val own = installed.find(isSelf)?.let { File(it.localPath).nameWithoutExtension }
        val plain = sanitizeName(internalName)
        return listOfNotNull(own, plain).firstOrNull { it !in taken } ?: "$plain-${repoTag(repoUrl)}"
    }

    /**
     * Reserves unique local file names for a batch of parallel downloads so two
     * same-named extensions can never write to the same .cs3 at once.
     */
    fun reserveFileBases(plugins: List<AvailablePlugin>): Map<AvailablePlugin, String> {
        val reserved = mutableSetOf<String>()
        return plugins.associateWith { ap ->
            var base = fileBaseFor(ap.plugin.internalName, ap.repoEntry.url)
            if (!reserved.add(base)) {
                var suffix = 2
                while (!reserved.add("$base-$suffix")) suffix++
                base = "$base-$suffix"
            }
            base
        }
    }

    /** Downloads a batch with bounded concurrency, then commits the successful ones. */
    suspend fun downloadBatch(
        targets: Map<AvailablePlugin, String>,
        cacheDir: String,
    ): List<Pair<AvailablePlugin, File?>> = supervisorScope {
        targets.map { (ap, base) ->
            async(Dispatchers.IO) {
                downloadSemaphore.withPermit {
                    RepoState.setInstallState(ap.plugin.internalName, PluginInstallState.Installing("Downloading…"))
                    ap to PluginRepository.downloadPlugin(ap.plugin, cacheDir, base)
                }
            }
        }.awaitAll()
    }

    /** Commits the successful downloads from [downloadBatch] and persists the install list. */
    fun commitDownloaded(results: List<Pair<AvailablePlugin, File?>>, cacheDir: String): Int {
        var ok = 0
        results.forEach { (ap, file) ->
            if (file != null) {
                RepoState.markInstalled(installedFrom(ap, file))
                ok++
            } else {
                RepoState.setInstallState(ap.plugin.internalName, PluginInstallState.Failed("Download failed"))
            }
        }
        saveInstalledPlugins(cacheDir)
        return ok
    }

    /**
     * Startup fix for older installs: plugins whose names differ only in case or symbols
     * ("Reanime" from one repo, "ReAnime" from another) shared one .cs3, so both ran whichever
     * was downloaded last. The plugin whose hash the file matches keeps it; the others get a
     * file of their own, re-downloaded by [repairMissingFiles]. Returns how many were moved.
     */
    fun separateSharedFiles(cacheDir: String): Int {
        val installed = loadInstalledPlugins(cacheDir)
        val groups = installed.groupBy { File(it.localPath).absolutePath.lowercase() }.values.filter { it.size > 1 }
        if (groups.isEmpty()) return 0
        val moved = mutableMapOf<InstalledPlugin, InstalledPlugin>()
        for (group in groups) {
            val file = File(group.first().localPath)
            val actual = if (file.exists()) runCatching { PluginRepository.sha256(file) }.getOrNull() else null
            val owner = group.find { it.fileHash != null && it.fileHash == actual } ?: group.first()
            group.filter { it !== owner }.forEach { p ->
                val base = "${sanitizeName(p.internalName)}-${repoTag(p.repoUrl)}"
                moved[p] = p.copy(localPath = File(file.parentFile, "$base.cs3").absolutePath)
            }
        }
        val updated = installed.map { moved[it] ?: it }
        writeInstalled(cacheDir, updated)
        RepoState.setInstalledPlugins(updated)
        ServerState.warn("Gave ${moved.size} extension(s) their own file (shared with a same-named one from another repo): " +
            moved.keys.joinToString { "${it.displayName} [${it.repoUrl.substringAfter("githubusercontent.com/").substringBefore('/')}]" })
        return moved.size
    }

    private fun writeInstalled(cacheDir: String, plugins: List<InstalledPlugin>) {
        try {
            installedFile(cacheDir).writeText(installedJson.encodeToString(plugins))
        } catch (_: Exception) {}
    }

    /**
     * Auto-updates any installed plugin that has UpdateAvailable state.
     *
     * For each outdated plugin:
     *  1. Snapshots its current enabled/disabled state.
     *  2. Explicitly deletes the old .cs3 file from disk (uninstall).
     *  3. Downloads and installs the new version.
     *  4. Restores the previously captured enabled/disabled state.
     */
    suspend fun autoUpdateInstalled(cacheDir: String) {
        val available = RepoState.availablePlugins.value
        val installed = RepoState.installedPlugins.value
        val targets = installed.mapNotNull { inst ->
            if (RepoState.getInstallState(inst.internalName) !is PluginInstallState.UpdateAvailable) return@mapNotNull null
            val ap = available.find {
                it.plugin.internalName == inst.internalName && it.repoEntry.url == inst.repoUrl
            } ?: return@mapNotNull null
            // Snapshot the enabled/disabled state before touching anything.
            val wasDisabled = com.cncverse.stremiobridge.server.StremioServer.disabledPlugins
                .contains(inst.internalName)
            Triple(inst, ap, wasDisabled)
        }
        if (targets.isEmpty()) return

        ServerState.info("Auto-updating ${targets.size} extension(s) in parallel…")
        // Download + hash-verify every new version before replacing any old file:
        // a CDN may still serve the old build right after a release.
        val bases = targets.associate { (inst, ap, _) -> ap to fileBaseFor(inst.internalName, inst.repoUrl) }
        val results = downloadBatch(bases, cacheDir).associate { (ap, file) -> ap.plugin.internalName to file }

        targets.forEach { (inst, ap, wasDisabled) ->
            val file = results[ap.plugin.internalName]
            if (file == null) {
                // Keep running the installed version; retried on the next check
                RepoState.markInstalled(inst)
                RepoState.setInstallState(inst.internalName, PluginInstallState.UpdateAvailable(ap.plugin.version))
                ServerState.warn("Update of '${inst.displayName}' to v${ap.plugin.version} failed — keeping v${inst.version}")
                return@forEach
            }
            RepoState.markInstalled(installedFrom(ap, file))
            com.cncverse.stremiobridge.server.StremioServer.setPluginDisabled(
                inst.internalName,
                disabled = wasDisabled,
            )
            ServerState.info(
                "'${inst.displayName}' updated successfully — " +
                    if (wasDisabled) "kept disabled" else "re-enabled"
            )
        }
        saveInstalledPlugins(cacheDir)
    }

    /**
     * Self-heal: re-downloads installed plugins whose .cs3 file is missing on
     * disk (a failed update, manual cleanup…). Returns how many were restored;
     * the caller reloads once afterwards.
     */
    suspend fun repairMissingFiles(cacheDir: String): Int {
        val available = RepoState.availablePlugins.value
        val missing = RepoState.installedPlugins.value.filter { !File(it.localPath).exists() }
        if (missing.isEmpty()) return 0
        ServerState.warn("Re-downloading ${missing.size} installed extension(s) with a missing file: " +
            missing.joinToString { it.displayName })
        val pairs = missing.mapNotNull { inst ->
            val ap = available.find { it.plugin.internalName == inst.internalName && it.repoEntry.url == inst.repoUrl }
                ?: available.find { it.plugin.internalName == inst.internalName }
            ap?.let { it to fileBaseFor(inst.internalName, inst.repoUrl) }
        }
        val results = downloadBatch(pairs.toMap(), cacheDir)
        results.forEach { (ap, file) ->
            if (file != null) {
                RepoState.markInstalled(installedFrom(ap, file))
            } else {
                RepoState.setInstallState(ap.plugin.internalName, PluginInstallState.Failed("Download failed"))
            }
        }
        // Keep records for anything we couldn't resolve/download; retried next check
        val restored = results.count { it.second != null }
        // Missing entries with no available plugin keep their original record in memory
        saveInstalledPlugins(cacheDir)
        return restored
    }

    /** Returns locally available .cs3 files for all installed plugins. */
    fun getInstalledFiles(cacheDir: String): Map<String, File> {
        val dir = File(cacheDir, "plugins")
        if (!dir.exists()) return emptyMap()
        return RepoState.installedPlugins.value.mapNotNull { inst ->
            val f = File(inst.localPath)
            if (f.exists()) inst.internalName to f else null
        }.toMap()
    }
}
