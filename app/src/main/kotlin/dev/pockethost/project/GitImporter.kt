package dev.pockethost.project

import dev.pockethost.core.git.GitSource
import dev.pockethost.core.reliability.RetryPolicy
import dev.pockethost.core.transfer.ResumableDownloader
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Downloads a snapshot of a Git repository through its host's archive endpoint.
 *
 * Transient network failures are retried with back-off, and an interrupted download resumes from
 * where it stopped. The archive is then extracted with the same safety limits as a ZIP import.
 */
class GitImporter(
    private val cacheDir: File,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
) {
    private val downloader = ResumableDownloader(http)
    private val json = Json { ignoreUnknownKeys = true }

    data class Fetched(val spec: GitSource.Spec, val resolvedRef: String?, val archive: File, val sha256: String)

    class GitImportException(message: String) : Exception(message)

    suspend fun fetch(url: String, ref: String?, token: String?): Fetched {
        val spec = when (val p = GitSource.parse(url, ref?.takeIf { it.isNotBlank() })) {
            is GitSource.Parsed.Ok -> p.spec
            is GitSource.Parsed.Unsupported -> throw GitImportException(p.reason)
        }
        val headers = GitSource.authHeaders(spec, token) + ("User-Agent" to "PocketHost")
        val resolved = spec.ref ?: GitSource.defaultBranchUrl(spec)?.let { defaultBranch(it, headers) }
        val archiveUrl = GitSource.archiveUrl(spec, resolved)
        val dest = File(cacheDir, "git-${dev.pockethost.project.FileOps.sha256(archiveUrl).take(16)}.zip")

        val policy = RetryPolicy(maxAttempts = 4, baseDelayMillis = 1_000, maxDelayMillis = 8_000)
        var attempt = 0
        while (true) {
            attempt++
            try {
                val r = downloader.download(archiveUrl, dest, headers = headers, maxBytes = ZipImporter.MAX_TOTAL_BYTES)
                return Fetched(spec, resolved, r.file, r.sha256)
            } catch (e: ResumableDownloader.DownloadException) {
                val friendly = when {
                    e.message?.contains("HTTP 404") == true -> "Repository or ref not found (or it is private and needs a token)"
                    e.message?.contains("HTTP 401") == true || e.message?.contains("HTTP 403") == true -> "Access denied. For a private repository, add a token with read access."
                    else -> e.message ?: "download failed"
                }
                if (!e.category.isRetryable) throw GitImportException(friendly)
                val wait = policy.delayFor(attempt) ?: throw GitImportException("$friendly (gave up after $attempt attempts)")
                delay(wait)
            }
        }
    }

    private fun defaultBranch(apiUrl: String, headers: Map<String, String>): String {
        val req = Request.Builder().url(apiUrl).apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw GitImportException("Could not read repository details (HTTP ${r.code})")
            val obj = json.parseToJsonElement(r.body.string()).jsonObject
            return obj["default_branch"]?.jsonPrimitive?.content ?: "main"
        }
    }
}
