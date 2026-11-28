package dev.pockethost.core.reliability

/**
 * Classification that decides whether and how a failed operation is retried.
 *
 * Blindly retrying everything is harmful: retrying a 400 wastes resources, and retrying a
 * non-idempotent call that actually succeeded can duplicate side effects. The job processor uses
 * this category together with the operation's idempotency to make that decision.
 */
enum class FailureCategory {
    /** Transient and safe to retry (timeouts, connection resets, DNS hiccups, 5xx, 429). */
    TRANSIENT,

    /** The remote asked us to back off for a specific time (HTTP 429 / 503 with Retry-After). */
    RATE_LIMITED,

    /** Caller error that will fail again identically (4xx other than 408/429). Do not retry. */
    PERMANENT,

    /** Authentication or authorization failure. Do not retry without new credentials. */
    AUTH,

    /** Outcome is unknown because the response was lost mid-flight. Retry only if idempotent. */
    INDETERMINATE;

    val isRetryable: Boolean
        get() = this == TRANSIENT || this == RATE_LIMITED

    companion object {
        /**
         * Categorise a completed HTTP exchange by status code.
         */
        fun fromHttpStatus(status: Int): FailureCategory = when (status) {
            in 200..399 -> error("status $status is not a failure")
            408 -> TRANSIENT
            429 -> RATE_LIMITED
            401, 403 -> AUTH
            in 400..499 -> PERMANENT
            503 -> RATE_LIMITED
            in 500..599 -> TRANSIENT
            else -> PERMANENT
        }

        /**
         * Categorise a transport-level exception that occurred before a full response was read.
         *
         * @param responseStarted true if any response bytes were received (so a non-idempotent
         *   request may have been processed by the server).
         */
        fun fromTransport(responseStarted: Boolean): FailureCategory =
            if (responseStarted) INDETERMINATE else TRANSIENT
    }
}
