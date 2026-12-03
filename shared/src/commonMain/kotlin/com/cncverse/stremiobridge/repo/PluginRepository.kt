package com.cncverse.stremiobridge.repo

import com.cncverse.stremiobridge.model.CncRepository
import com.cncverse.stremiobridge.model.SitePlugin
import com.cncverse.stremiobridge.state.ServerState
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest

private val repoJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

private const val BROWSER_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

/**
 * Low-level HTTP helpers for fetching repo metadata and downloading plugin files.
 */
object PluginRepository {

    internal var httpClient = HttpClient(CIO) {
        install(ContentNegotiation) { json(repoJson) }
        install(HttpTimeout) {
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 30_000
        }
        engine { requestTimeout = 30_000 }
        defaultRequest {
            header(HttpHeaders.UserAgent, BROWSER_USER_AGENT)
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml,application/xml;q=0.9,application/json,text/plain,*/*;q=0.8")
            header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9")
            header("Sec-Ch-Ua", "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"")
            header("Sec-Ch-Ua-Mobile", "?0")
            header("Sec-Ch-Ua-Platform", "\"Windows\"")
            header("Sec-Fetch-Dest", "empty")
            header("Sec-Fetch-Mode", "cors")
            header("Sec-Fetch-Site", "cross-site")
        }
    }

    /**
     * Converts a `raw.githubusercontent.com` URL to its jsDelivr CDN mirror.
     * Returns null if the URL is not a GitHub raw URL.
     *
     * `https://raw.githubusercontent.com/USER/REPO/refs/heads/BRANCH/FILE`
     * `https://raw.githubusercontent.com/USER/REPO/BRANCH/FILE`
     * → `https://cdn.jsdelivr.net/gh/USER/REPO@BRANCH/FILE`
     */
    private fun githubRawToJsDelivr(url: String): String? {
        // Match both /refs/heads/BRANCH/PATH and /BRANCH/PATH formats
        val regex = Regex("""https?://raw\.githubusercontent\.com/([^/]+)/([^/]+)/(?:refs/heads/)?([^/]+)/(.+)""")
        val match = regex.matchEntire(url) ?: return null
        val (user, repo, branch, path) = match.destructured
        return "https://cdn.jsdelivr.net/gh/$user/$repo@$branch/$path"
    }

    private fun HttpRequestBuilder.applyGitHubBrowserHeaders(url: String) {
        if (url.contains("githubusercontent.com") || url.contains("github.com")) {
            header(HttpHeaders.Referrer, "https://github.com/")
            header(HttpHeaders.Origin, "https://github.com")
            header(HttpHeaders.CacheControl, "no-cache")
            header(HttpHeaders.Pragma, "no-cache")
        }
    }

    /**
     * Resolves a CloudStream shortcode (e.g., "Hexated") to a full repository URL.
     * If the input is already a URL or invalid, it returns the input unchanged.
     */
    suspend fun resolveShortCode(url: String): String = withContext(Dispatchers.IO) {
        val trimmed = url.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return@withContext trimmed
        if (!trimmed.matches("^[a-zA-Z0-9!_-]+$".toRegex())) return@withContext trimmed

        val isPyMd = trimmed.startsWith("!")
        val baseUrl = if (isPyMd) "https://py.md/${trimmed.removePrefix("!")}" else "https://cutt.ly/$trimmed"
        
        try {
            // We use a temporary client that does not follow redirects to read the Location header.
            val tempClient = HttpClient(CIO) {
                followRedirects = false
                defaultRequest {
                    header(HttpHeaders.UserAgent, BROWSER_USER_AGENT)
                    header(HttpHeaders.Accept, "*/*")
                    header(HttpHeaders.AcceptLanguage, "en-US,en;q=0.9")
                }
            }
            val response = tempClient.get(baseUrl)
            val location = response.headers["Location"]
            tempClient.close()
            
            if (location != null) {
                if (location.startsWith("https://cutt.ly/404") || location.removeSuffix("/") == "https://cutt.ly" ||
                    location.startsWith("https://py.md/404") || location.removeSuffix("/") == "https://py.md"
                ) {
                    return@withContext trimmed
                }
                return@withContext location
            }
            trimmed
        } catch (e: Exception) {
            ServerState.warn("Failed to resolve shortcode '$trimmed': ${e.message}")
            trimmed
        }
    }

    /**
     * Original URL first, jsDelivr mirror only as a fallback: jsDelivr caches
     * GitHub branch refs for hours, so trying it first serves stale repo
     * listings and stale .cs3 files under a newer version number.
     */
    private fun getCandidateUrls(url: String): List<String> = buildList {
        add(url)
        githubRawToJsDelivr(url)?.let { add(it) }
    }

    private sealed class Attempt<out T> {
        data class Ok<T>(val url: String, val value: T) : Attempt<T>()
        data class Err(val url: String, val message: String) : Attempt<Nothing>()
    }

    /**
     * Probes every usable candidate in parallel and returns the first *valid*
     * response. Isolated URLs are skipped; a failure or an invalid body is
     * recorded in [LinkHealth] so bad mirrors stop being tried. The original
     * URL gets a short head start because a CDN mirror can serve stale files.
     */
    private suspend fun <T> fetchFirstWorking(
        urls: List<String>,
        label: String,
        staggerMs: Long = 150L,
        fetch: suspend (String) -> T,
    ): Pair<String, T>? {
        val candidates = LinkHealth.usable(urls)
        if (candidates.isEmpty()) return null

        return supervisorScope {
            val channel = Channel<Attempt<T>>(Channel.RENDEZVOUS)
            val jobs = candidates.mapIndexed { index, url ->
                launch(Dispatchers.IO) {
                    if (index > 0) delay(staggerMs * index)
                    val attempt = try {
                        Attempt.Ok(url, fetch(url))
                    } catch (e: Exception) {
                        Attempt.Err(url, e.message ?: e::class.simpleName ?: "failed")
                    }
                    channel.send(attempt)
                }
            }

            var winner: Pair<String, T>? = null
            var failures = 0
            try {
                withTimeout(20_000L) {
                    while (winner == null && failures < jobs.size) {
                        when (val attempt = channel.receive()) {
                            is Attempt.Ok -> {
                                LinkHealth.recordSuccess(attempt.url)
                                winner = attempt.url to attempt.value
                            }
                            is Attempt.Err -> {
                                failures++
                                LinkHealth.recordFailure(attempt.url)
                                ServerState.warn("$label failed from ${attempt.url}: ${attempt.message}")
                            }
                        }
                    }
                }
            } catch (e: TimeoutCancellationException) {
                ServerState.warn("$label timed out probing ${candidates.size} link(s)")
            } finally {
                jobs.forEach { it.cancel() }
                channel.close()
            }
            winner
        }
    }

    /**
     * Fetches the top-level [CncRepository] manifest from [url].
     * Falls back to jsDelivr CDN mirror for GitHub raw URLs on failure.
     * Returns null on failure.
     */
    suspend fun fetchRepoMeta(url: String): CncRepository? {
        val result = fetchFirstWorking(
            urls = getCandidateUrls(url),
            label = "Repo meta",
            staggerMs = 350L, // metadata must be fresh: give the original a real head start
        ) { candidate ->
            val text = httpClient.get(candidate) {
                applyGitHubBrowserHeaders(candidate)
            }.bodyAsText()
            repoJson.decodeFromString<CncRepository>(text)
        }
        if (result == null) {
            ServerState.warn("Failed to fetch repo meta from $url")
            return null
        }
        if (result.first != url) ServerState.info("Fetched repo meta via CDN mirror")
        return result.second
    }

    /**
     * Fetches all [SitePlugin] entries from a single plugin-list URL.
     * Falls back to jsDelivr CDN mirror for GitHub raw URLs on failure.
     */
    suspend fun fetchPluginsFromUrl(listUrl: String): List<SitePlugin> {
        val result = fetchFirstWorking(
            urls = getCandidateUrls(listUrl),
            label = "Plugin list",
            staggerMs = 300L,
        ) { candidate ->
            val text = httpClient.get(candidate) {
                applyGitHubBrowserHeaders(candidate)
            }.bodyAsText()
            repoJson.decodeFromString<List<SitePlugin>>(text)
        }
        if (result == null) {
            ServerState.warn("Failed to fetch plugin list from $listUrl")
            return emptyList()
        }
        if (result.first != listUrl) ServerState.info("Fetched plugin list via CDN mirror")
        return result.second
    }

    /**
     * Downloads a single plugin's .cs3 file to the cache directory.
     * Returns the local [File] on success, null on failure.
     * Skips download if file already exists and hash matches.
     * [fileBase] is the file name without ".cs3" (repo-specific when two repos' names collide).
     */
    suspend fun downloadPlugin(
        plugin: SitePlugin,
        cacheDir: String,
        fileBase: String = plugin.internalName.sanitize(),
    ): File? = withContext(Dispatchers.IO) {
            val dir = File(cacheDir, "plugins").also { it.mkdirs() }
            val fileName = "$fileBase.cs3"
            val destFile = File(dir, fileName)

            // Skip download if cached with matching hash
            if (destFile.exists() && plugin.fileHash != null && sha256(destFile) == plugin.fileHash) {
                return@withContext destFile
            }

            val safeUrl = plugin.url.replace(" ", "%20")
            ServerState.info("Downloading '${plugin.name}' (probing ${getCandidateUrls(safeUrl).size} link(s))…")
            val result = fetchFirstWorking(
                urls = getCandidateUrls(safeUrl),
                label = "Download '${plugin.name}'",
                staggerMs = 120L,
            ) { candidate ->
                val bytes = httpClient.get(candidate) {
                    applyGitHubBrowserHeaders(candidate)
                }.readRawBytes()
                if (plugin.fileHash != null) {
                    val hash = sha256Bytes(bytes)
                    if (hash != plugin.fileHash) {
                        throw IllegalStateException("hash mismatch (expected ${plugin.fileHash}, got $hash)")
                    }
                }
                bytes
            }
            if (result == null) {
                ServerState.error("Failed to download '${plugin.name}' — no working link")
                return@withContext null
            }
            if (result.first != safeUrl) ServerState.info("Downloaded '${plugin.name}' via CDN mirror")

            // Verified bytes → temp file → rename: the plugin file is never half-written
            val bytes = result.second
            val tmp = File(dir, "$fileName.part")
            try {
                tmp.writeBytes(bytes)
                try {
                    java.nio.file.Files.move(tmp.toPath(), destFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    java.nio.file.Files.move(tmp.toPath(), destFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
                ServerState.info("Downloaded '${plugin.name}' (${bytes.size / 1024} KB)")
                destFile
            } catch (e: Exception) {
                tmp.delete()
                ServerState.error("Failed to write '${plugin.name}': ${e.message}")
                null
            }
        }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buf = ByteArray(8192)
            var read = stream.read(buf)
            while (read != -1) {
                digest.update(buf, 0, read)
                read = stream.read(buf)
            }
        }
        return "sha256-" + digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256Bytes(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(bytes)
        return "sha256-" + digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun String.sanitize(): String =
        replace(Regex("[^A-Za-z0-9._-]"), "_").lowercase()
}
