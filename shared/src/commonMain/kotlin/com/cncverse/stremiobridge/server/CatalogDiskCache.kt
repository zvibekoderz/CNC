package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.model.StremioMeta
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * The home-page catalogs of the last run, kept on disk.
 *
 * The bridge binds its HTTP port before the extensions are loaded (~30 s on the TV).
 * A player that opens a catalog in that window used to get an empty list, which the
 * client happily cached — the add-on then looked broken although it was only still
 * starting. With this cache the catalog of the last run is served right away, and
 * the fresh data replaces it as soon as the extensions are up.
 *
 * Only home pages are kept (no search, no genre): they are what a player asks for
 * when the add-on is opened, and they are the pages the bridge pre-warms anyway.
 */
class CatalogDiskCache(
    private val dir: File,
    private val json: Json,
) {
    /** Largest single catalog kept (encoded): the live-TV playlists are much bigger. */
    private val maxFileBytes = 6L * 1024 * 1024

    /** Total size kept on disk. */
    private val maxTotalBytes = 250L * 1024 * 1024

    private fun fileFor(key: String) = File(dir, safeName(key) + ".json")

    private fun safeName(key: String): String =
        key.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(120)

    /** The catalog of the last run for [key], or null when there is none. */
    fun read(key: String): List<StremioMeta>? = runCatching {
        val file = fileFor(key)
        if (!file.exists()) return null
        json.decodeFromString<List<StremioMeta>>(file.readText())
    }.getOrNull()

    /** Stores a catalog for the next start. Too big catalogs are skipped. */
    fun write(key: String, metas: List<StremioMeta>) {
        if (metas.isEmpty()) return
        runCatching {
            val text = json.encodeToString(metas)
            if (text.length > maxFileBytes) return
            if (!dir.exists() && !dir.mkdirs()) return
            val file = fileFor(key)
            val tmp = File(dir, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
            prune()
        }
    }

    /** Drops the oldest catalogs until the total fits the cap. */
    private fun prune() {
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxTotalBytes) return
        files.sortedBy { it.lastModified() }.forEach { file ->
            if (total <= maxTotalBytes) return
            total -= file.length()
            file.delete()
        }
    }
}
