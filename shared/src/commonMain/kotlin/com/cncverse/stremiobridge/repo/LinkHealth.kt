package com.cncverse.stremiobridge.repo

import com.cncverse.stremiobridge.state.ServerState
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** Persisted health of one repository / plugin download URL. */
@Serializable
data class LinkHealthRecord(
    val url: String = "",
    val successes: Int = 0,
    val failures: Int = 0,
    val lastSuccessMs: Long = 0L,
    val lastFailureMs: Long = 0L,
    val blockedUntilMs: Long = 0L,
)

@Serializable
private data class LinkHealthFile(val records: List<LinkHealthRecord> = emptyList())

/**
 * Remembers which repo / plugin URLs actually worked.
 *
 * A URL that fails twice is isolated with an exponential backoff (5 min, 10 min,
 * 20 min … capped at 6 hours) and is not tried again until that window expires.
 * A success clears the failures immediately. The state is persisted next to the
 * installed plugins so it survives a TV reboot.
 */
object LinkHealth {
    private const val FILE_NAME = "link_health.json"
    private const val FAILURES_BEFORE_ISOLATION = 2
    private const val BASE_BLOCK_MS = 5 * 60 * 1000L
    private const val MAX_BLOCK_MS = 6 * 60 * 60 * 1000L
    private const val RECORD_TTL_MS = 7 * 24 * 60 * 60 * 1000L

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    private var file: File? = null
    private var configuredDir: String? = null
    private var records = mutableMapOf<String, LinkHealthRecord>()

    /** Idempotent; safe to call on every startup and before every refresh. */
    fun configure(cacheDir: String) {
        if (cacheDir.isBlank()) return
        synchronized(lock) {
            if (cacheDir == configuredDir) return
            configuredDir = cacheDir
            file = File(cacheDir, FILE_NAME)
            records = try {
                val f = file!!
                if (f.exists()) {
                    json.decodeFromString<LinkHealthFile>(f.readText()).records
                        .associateBy { it.url }.toMutableMap()
                } else {
                    mutableMapOf()
                }
            } catch (e: Exception) {
                ServerState.warn("Could not read link health: ${e.message}")
                mutableMapOf()
            }
        }
    }

    /** False while a URL is isolated. Unknown URLs are always usable. */
    fun isUsable(url: String, now: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val record = records[url]
        record == null || record.blockedUntilMs <= now
    }

    /**
     * Filters out isolated URLs. If every candidate is isolated, the first one
     * (always the original URL) is retried once so a recovered host can heal.
     */
    fun usable(urls: List<String>, now: Long = System.currentTimeMillis()): List<String> {
        if (urls.isEmpty()) return emptyList()
        synchronized(lock) {
            val ok = urls.filter { url ->
                val record = records[url]
                record == null || record.blockedUntilMs <= now
            }
            return ok.ifEmpty { listOf(urls.first()) }
        }
    }

    fun recordSuccess(url: String) {
        synchronized(lock) {
            val previous = records[url] ?: LinkHealthRecord(url = url)
            records[url] = previous.copy(
                successes = previous.successes + 1,
                failures = 0,
                lastSuccessMs = System.currentTimeMillis(),
                blockedUntilMs = 0L,
            )
            persistLocked()
        }
    }

    fun recordFailure(url: String) {
        synchronized(lock) {
            val previous = records[url] ?: LinkHealthRecord(url = url)
            val failures = previous.failures + 1
            val blockedUntil = if (failures >= FAILURES_BEFORE_ISOLATION) {
                val step = minOf(failures - FAILURES_BEFORE_ISOLATION + 1, 7)
                System.currentTimeMillis() + minOf(BASE_BLOCK_MS * (1L shl (step - 1)), MAX_BLOCK_MS)
            } else {
                previous.blockedUntilMs
            }
            records[url] = previous.copy(
                failures = failures,
                lastFailureMs = System.currentTimeMillis(),
                blockedUntilMs = blockedUntil,
            )
            if (failures >= FAILURES_BEFORE_ISOLATION) {
                ServerState.warn("Isolated failing link for ${backoffMinutes(step = failures)} min: $url")
            }
            persistLocked()
        }
    }

    fun snapshot(): List<LinkHealthRecord> = synchronized(lock) { records.values.toList() }

    fun isolatedCount(now: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        records.values.count { it.blockedUntilMs > now }
    }

    /** Clear isolation so links are retried on the next refresh. */
    fun retryIsolated() {
        synchronized(lock) {
            records = records.mapValues { (_, r) -> r.copy(failures = 0, blockedUntilMs = 0L) }.toMutableMap()
            persistLocked()
        }
    }

    fun clear() {
        synchronized(lock) {
            records.clear()
            persistLocked()
        }
    }

    private fun backoffMinutes(step: Int): Long {
        val n = minOf(maxOf(step - FAILURES_BEFORE_ISOLATION + 1, 1), 7)
        return minOf(BASE_BLOCK_MS * (1L shl (n - 1)), MAX_BLOCK_MS) / 60_000L
    }

    private fun persistLocked() {
        val f = file ?: return
        try {
            val now = System.currentTimeMillis()
            records.entries.removeAll { (_, r) ->
                r.blockedUntilMs <= now && maxOf(r.lastSuccessMs, r.lastFailureMs) < now - RECORD_TTL_MS
            }
            f.parentFile?.mkdirs()
            f.writeText(json.encodeToString(LinkHealthFile(records.values.toList())))
        } catch (e: Exception) {
            ServerState.warn("Could not save link health: ${e.message}")
        }
    }
}
