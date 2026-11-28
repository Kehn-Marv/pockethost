package dev.pockethost.core.transfer

/**
 * Durable state of a resumable download, persisted so a transfer can continue across process death
 * and connectivity changes.
 */
data class DownloadState(
    val url: String,
    val bytesDownloaded: Long = 0,
    val totalBytes: Long? = null,
    /** Server validator captured on the first response, used with If-Range to detect changes. */
    val validator: String? = null,
    val expectedSha256: String? = null,
) {
    val isComplete: Boolean get() = totalBytes != null && bytesDownloaded >= totalBytes!!
}

/**
 * The request headers to send for the next attempt.
 */
data class RangeRequest(val headers: Map<String, String>)

/**
 * What to do with a server response, decided purely from status and headers.
 */
sealed interface ResumeDecision {
    /** Append body bytes to the existing partial file starting at the current offset. */
    data object AppendFromOffset : ResumeDecision

    /** Server ignored the range (or resource changed): truncate and write from the start. */
    data object OverwriteFromStart : ResumeDecision

    /** We already have the whole file; verify and finish. */
    data object AlreadyComplete : ResumeDecision

    /** The server does not support what we need; the caller must restart without a range. */
    data class Restart(val reason: String) : ResumeDecision

    /** A non-recoverable HTTP error. */
    data class Failed(val status: Int) : ResumeDecision
}

/**
 * Pure planner for HTTP range resumption. No IO: callers feed it persisted [DownloadState] and the
 * status/headers they observed, and it returns the next request and how to interpret the response.
 */
object ResumableDownloadPlan {

    fun nextRequest(state: DownloadState): RangeRequest {
        val headers = mutableMapOf<String, String>()
        if (state.bytesDownloaded > 0) {
            headers["Range"] = "bytes=${state.bytesDownloaded}-"
            if (state.validator != null) {
                // If-Range: only honour the range if the resource is unchanged; otherwise the
                // server replies 200 with the full body and we restart cleanly.
                headers["If-Range"] = state.validator
            }
        }
        return RangeRequest(headers)
    }

    fun interpret(
        state: DownloadState,
        status: Int,
        acceptRangesHeader: String?,
    ): ResumeDecision = when (status) {
        206 -> ResumeDecision.AppendFromOffset
        200 -> if (state.bytesDownloaded > 0) ResumeDecision.OverwriteFromStart else ResumeDecision.AppendFromOffset
        416 -> {
            // Requested range not satisfiable. If we believe we already have the whole thing, treat
            // as complete; otherwise the partial file is bogus and we must start over.
            if (state.totalBytes != null && state.bytesDownloaded >= state.totalBytes) {
                ResumeDecision.AlreadyComplete
            } else {
                ResumeDecision.Restart("server rejected range; partial data discarded")
            }
        }
        in 500..599 -> ResumeDecision.Failed(status) // caller retries per RetryPolicy
        else -> if (status in 200..299) ResumeDecision.AppendFromOffset else ResumeDecision.Failed(status)
    }

    /** Case-insensitive hex comparison for checksum verification after a transfer completes. */
    fun checksumMatches(expectedSha256: String?, actualSha256: String): Boolean {
        if (expectedSha256 == null) return true // nothing to verify against
        return expectedSha256.trim().equals(actualSha256.trim(), ignoreCase = true)
    }
}
