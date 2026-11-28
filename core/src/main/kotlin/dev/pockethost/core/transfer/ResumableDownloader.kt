package dev.pockethost.core.transfer

import dev.pockethost.core.reliability.FailureCategory
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Downloads a URL to a file, resuming across interruptions when the server supports byte ranges.
 *
 * Progress lives in `<dest>.part` with metadata in `<dest>.part.json`. A resumed request sends
 * `Range` plus `If-Range` with the validator (ETag or Last-Modified) from the first response, so if
 * the file changed on the server it is fetched fresh instead of being spliced together from two
 * versions. The finished file is checksum-verified (when a checksum is known) and only then moved
 * into place atomically; a corrupt download is deleted, never published.
 */
class ResumableDownloader(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build(),
) {
    @Serializable
    private data class Meta(val url: String, val validator: String? = null, val total: Long? = null)

    class DownloadException(val category: FailureCategory, message: String) : IOException(message)

    data class Result(val file: File, val bytes: Long, val sha256: String, val resumedFrom: Long)

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Fetches [url] into [dest]. Safe to call again after any failure: it continues where it stopped.
     * Throws [DownloadException] with a retry category on failure.
     */
    fun download(
        url: String,
        dest: File,
        expectedSha256: String? = null,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Long = 1L shl 30,
        onProgress: (downloaded: Long, total: Long?) -> Unit = { _, _ -> },
    ): Result {
        dest.parentFile?.mkdirs()
        val part = File(dest.parentFile, dest.name + ".part")
        val metaFile = File(dest.parentFile, dest.name + ".part.json")

        var meta = metaFile.takeIf { it.exists() }?.let { runCatching { json.decodeFromString(Meta.serializer(), it.readText()) }.getOrNull() }
        if (meta?.url != url) {
            // Different (or no) previous attempt: start clean.
            part.delete()
            meta = Meta(url)
        }
        val have = if (part.exists()) part.length() else 0L
        val state = DownloadState(url, bytesDownloaded = have, totalBytes = meta.total, validator = meta.validator, expectedSha256 = expectedSha256)

        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        ResumableDownloadPlan.nextRequest(state).headers.forEach { (k, v) -> builder.header(k, v) }

        val response = try {
            http.newCall(builder.build()).execute()
        } catch (e: IOException) {
            throw DownloadException(FailureCategory.TRANSIENT, "network error: ${e.message}")
        }

        var resumedFrom = 0L
        response.use { r ->
            // A redirect reaches this point only when the client was told not to follow it (for
            // example one that would leave https). It is a refusal, not something to retry.
            if (r.code in 300..399) {
                // Only scheme and host: the rest of a redirect target can carry signed tokens.
                val target = r.header("Location")?.let { loc -> r.request.url.resolve(loc)?.let { "${it.scheme}://${it.host}" } }
                throw DownloadException(FailureCategory.PERMANENT, "redirect (HTTP ${r.code}) to ${target ?: "an unknown address"} was not followed")
            }
            when (val decision = ResumableDownloadPlan.interpret(state, r.code, r.header("Accept-Ranges"))) {
                is ResumeDecision.Failed -> throw DownloadException(
                    if (decision.status in 500..599 || decision.status == 429) FailureCategory.TRANSIENT else FailureCategory.fromHttpStatus(decision.status),
                    "HTTP ${decision.status}",
                )
                is ResumeDecision.Restart -> {
                    part.delete(); metaFile.delete()
                    throw DownloadException(FailureCategory.TRANSIENT, decision.reason)
                }
                ResumeDecision.AlreadyComplete -> Unit
                ResumeDecision.OverwriteFromStart, ResumeDecision.AppendFromOffset -> {
                    val append = decision == ResumeDecision.AppendFromOffset && r.code == 206
                    if (append) {
                        // Server must resume exactly where we stopped.
                        val start = r.header("Content-Range")?.let { CONTENT_RANGE.find(it)?.groupValues?.get(1)?.toLongOrNull() }
                        if (start != have) {
                            part.delete(); metaFile.delete()
                            throw DownloadException(FailureCategory.TRANSIENT, "server resumed at ${start ?: "?"} instead of $have")
                        }
                        resumedFrom = have
                    } else {
                        part.delete()
                    }
                    val total = when {
                        r.code == 206 -> r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                        else -> r.body.contentLength().takeIf { it >= 0 }
                    }
                    if (total != null && total > maxBytes) throw DownloadException(FailureCategory.PERMANENT, "file is larger than the ${maxBytes / (1024 * 1024)} MB limit")
                    val validator = r.header("ETag")?.takeUnless { it.startsWith("W/") } ?: r.header("Last-Modified")
                    metaFile.writeText(json.encodeToString(Meta.serializer(), Meta(url, validator, total)))

                    RandomAccessFile(part, "rw").use { raf ->
                        raf.seek(if (append) have else 0)
                        if (!append) raf.setLength(0)
                        var written = if (append) have else 0L
                        val buf = ByteArray(64 * 1024)
                        try {
                            r.body.byteStream().use { input ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n == -1) break
                                    raf.write(buf, 0, n)
                                    written += n
                                    if (written > maxBytes) throw DownloadException(FailureCategory.PERMANENT, "download exceeded the size limit")
                                    onProgress(written, total)
                                }
                            }
                        } catch (e: DownloadException) {
                            throw e
                        } catch (e: IOException) {
                            // Keep the partial file and its metadata: the next attempt resumes.
                            throw DownloadException(FailureCategory.TRANSIENT, "interrupted after $written bytes: ${e.message}")
                        }
                        raf.fd.sync()
                        if (total != null && written != total) {
                            throw DownloadException(FailureCategory.TRANSIENT, "incomplete: $written of $total bytes")
                        }
                    }
                }
            }
        }

        val sha = sha256(part)
        if (!ResumableDownloadPlan.checksumMatches(expectedSha256, sha)) {
            part.delete(); metaFile.delete()
            throw DownloadException(FailureCategory.PERMANENT, "checksum mismatch: expected $expectedSha256, got $sha. The corrupt file was deleted.")
        }
        Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        metaFile.delete()
        return Result(dest, dest.length(), sha, resumedFrom)
    }

    /** Removes leftovers of abandoned downloads in [dir] older than [maxAgeMillis]. */
    fun cleanup(dir: File, maxAgeMillis: Long, now: Long = System.currentTimeMillis()): Int {
        var n = 0
        dir.listFiles()?.filter { it.name.endsWith(".part") || it.name.endsWith(".part.json") }?.forEach {
            if (now - it.lastModified() > maxAgeMillis && it.delete()) n++
        }
        return n
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val CONTENT_RANGE = Regex("""bytes\s+(\d+)-\d+/(\d+|\*)""")

        /**
         * A client for downloads that must not change scheme on the way: it follows redirects that
         * keep the scheme (https to https), never one between https and http, which is then
         * reported as a refused redirect. With [followRedirects] false it follows none, for plain
         * http to the device itself.
         */
        fun strictClient(followRedirects: Boolean = true): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(followRedirects)
            .followSslRedirects(false)
            .build()
    }
}
