package dev.pockethost.core.reliability

import kotlin.random.Random

/**
 * Pure transition logic for the durable job queue.
 *
 * This object contains no IO and no clock of its own: the caller passes `now` and a [Random]. That
 * keeps every retry, dead-letter, and crash-recovery decision deterministically testable on the
 * host JVM, while the Android layer supplies persistence and real time.
 */
object JobProcessorLogic {

    /** Outcome of a single job execution reported by a worker. */
    sealed interface Outcome {
        data object Success : Outcome
        data class Failure(
            val category: FailureCategory,
            val message: String,
            /** Server-specified minimum wait, if any (from a Retry-After header). */
            val retryAfterMillis: Long? = null,
        ) : Outcome
    }

    /**
     * Lease a dispatchable job for execution. Returns the updated record, or null if the job is
     * not currently dispatchable (already running, terminal, or not yet due).
     */
    fun lease(job: JobRecord, now: Long, leaseMillis: Long): JobRecord? {
        if (!job.isDispatchable(now)) return null
        return job.copy(
            status = JobStatus.RUNNING,
            attempt = job.attempt + 1,
            startedAt = job.startedAt ?: now,
            leaseExpiresAt = now + leaseMillis,
        )
    }

    /** Apply a worker-reported [outcome] to a RUNNING job. */
    fun complete(
        job: JobRecord,
        outcome: Outcome,
        now: Long,
        policy: RetryPolicy,
        random: Random = Random.Default,
    ): JobRecord {
        check(job.status == JobStatus.RUNNING) { "only RUNNING jobs can complete; was ${job.status}" }
        return when (outcome) {
            Outcome.Success -> job.copy(
                status = JobStatus.SUCCEEDED,
                completedAt = now,
                leaseExpiresAt = null,
                lastError = null,
            )

            is Outcome.Failure -> decideAfterFailure(job, outcome, now, policy, random)
        }
    }

    /**
     * Recover a job whose worker died: a RUNNING job whose lease has expired is treated as a
     * transient failure of its current attempt and routed through the normal retry/dead-letter
     * decision. This is what makes crashes survivable without losing or duplicating work.
     */
    fun reclaimIfExpired(
        job: JobRecord,
        now: Long,
        policy: RetryPolicy,
        random: Random = Random.Default,
    ): JobRecord? {
        if (job.status != JobStatus.RUNNING) return null
        val lease = job.leaseExpiresAt ?: return null
        if (now < lease) return null
        val outcome = Outcome.Failure(
            // The outcome is genuinely unknown after a crash.
            category = if (job.idempotent) FailureCategory.TRANSIENT else FailureCategory.INDETERMINATE,
            message = "worker lease expired (presumed crashed)",
        )
        return decideAfterFailure(job, outcome, now, policy, random)
    }

    fun cancel(job: JobRecord, now: Long): JobRecord {
        if (job.isTerminal) return job
        return job.copy(status = JobStatus.CANCELLED, completedAt = now, leaseExpiresAt = null)
    }

    private fun decideAfterFailure(
        job: JobRecord,
        failure: Outcome.Failure,
        now: Long,
        policy: RetryPolicy,
        random: Random,
    ): JobRecord {
        val base = job.copy(
            leaseExpiresAt = null,
            lastError = failure.message,
            lastErrorCategory = failure.category,
        )

        // Retry transient/rate-limited failures. An ambiguous outcome (response lost mid-flight)
        // is only safe to retry when the job is idempotent; otherwise the operation may already
        // have taken effect on the server and must go to the dead-letter queue instead.
        val retryable = failure.category.isRetryable ||
            (failure.category == FailureCategory.INDETERMINATE && job.idempotent)

        if (!retryable) {
            return base.copy(status = JobStatus.DEAD_LETTER, completedAt = now)
        }

        val delay = policy.delayFor(job.attempt, random, failure.retryAfterMillis)
            ?: return base.copy(status = JobStatus.DEAD_LETTER, completedAt = now)

        return base.copy(
            status = JobStatus.RETRY_WAIT,
            availableAt = now + delay,
        )
    }
}
