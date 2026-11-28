package dev.pockethost.core.reliability

/**
 * Durable state of a single unit of background work.
 *
 * Every job is persisted before it runs and after every state change, so the queue survives
 * process death and device reboots. The in-memory scheduler is only a cache; this record (in the
 * encrypted database) is the source of truth.
 */
data class JobRecord(
    val id: String,
    val projectId: String,
    val type: String,
    /** Opaque reference (e.g. a row id or file path) to the payload. Never inline a secret here. */
    val payloadRef: String? = null,
    /** Caller-supplied key used to deduplicate logically identical submissions. */
    val idempotencyKey: String? = null,
    /** Whether re-running the job after an ambiguous outcome is safe. */
    val idempotent: Boolean = false,
    val status: JobStatus = JobStatus.PENDING,
    /** Number of attempts already started. */
    val attempt: Int = 0,
    val maxAttempts: Int = 5,
    val createdAt: Long,
    /** Earliest time the job may next run (used for scheduling and back-off). */
    val availableAt: Long = createdAt,
    /** When RUNNING, the time after which the lease is considered lost (worker crashed). */
    val leaseExpiresAt: Long? = null,
    val startedAt: Long? = null,
    val completedAt: Long? = null,
    val lastError: String? = null,
    val lastErrorCategory: FailureCategory? = null,
) {
    val isTerminal: Boolean
        get() = status == JobStatus.SUCCEEDED ||
            status == JobStatus.DEAD_LETTER ||
            status == JobStatus.CANCELLED

    /** Jobs that can be picked up for execution at [now]. */
    fun isDispatchable(now: Long): Boolean =
        (status == JobStatus.PENDING || status == JobStatus.RETRY_WAIT) && availableAt <= now
}

enum class JobStatus {
    /** Created, never attempted. */
    PENDING,

    /** Leased by a worker and currently executing. */
    RUNNING,

    /** Failed but eligible for another attempt after [JobRecord.availableAt]. */
    RETRY_WAIT,

    /** Completed successfully. */
    SUCCEEDED,

    /** Gave up after exhausting retries or because retrying was unsafe. */
    DEAD_LETTER,

    /** Cancelled by the user or because the owning project/deployment was removed. */
    CANCELLED,
}
