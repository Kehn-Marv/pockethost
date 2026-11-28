package dev.pockethost.core.reliability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class JobProcessorLogicTest {

    private fun job(
        attempt: Int = 0,
        status: JobStatus = JobStatus.PENDING,
        idempotent: Boolean = false,
        availableAt: Long = 0,
        leaseExpiresAt: Long? = null,
        maxAttempts: Int = 5,
    ) = JobRecord(
        id = "job_1",
        projectId = "proj_1",
        type = "http.call",
        idempotent = idempotent,
        status = status,
        attempt = attempt,
        maxAttempts = maxAttempts,
        createdAt = 0,
        availableAt = availableAt,
        leaseExpiresAt = leaseExpiresAt,
    )

    private val policy = RetryPolicy(maxAttempts = 3, baseDelayMillis = 1_000, jitter = RetryPolicy.Jitter.NONE)

    @Test
    fun `lease marks running and increments attempt`() {
        val leased = JobProcessorLogic.lease(job(), now = 100, leaseMillis = 30_000)!!
        assertEquals(JobStatus.RUNNING, leased.status)
        assertEquals(1, leased.attempt)
        assertEquals(100L, leased.startedAt)
        assertEquals(30_100L, leased.leaseExpiresAt)
    }

    @Test
    fun `cannot lease a job that is not yet due`() {
        assertNull(JobProcessorLogic.lease(job(availableAt = 500), now = 100, leaseMillis = 1))
    }

    @Test
    fun `success is terminal`() {
        val running = JobProcessorLogic.lease(job(), 0, 1_000)!!
        val done = JobProcessorLogic.complete(running, JobProcessorLogic.Outcome.Success, now = 10, policy = policy)
        assertEquals(JobStatus.SUCCEEDED, done.status)
        assertEquals(10L, done.completedAt)
        assertTrue(done.isTerminal)
    }

    @Test
    fun `transient failure schedules a retry with backoff`() {
        val running = JobProcessorLogic.lease(job(), 0, 1_000)!! // attempt = 1
        val out = JobProcessorLogic.Outcome.Failure(FailureCategory.TRANSIENT, "timeout")
        val next = JobProcessorLogic.complete(running, out, now = 10, policy = policy, random = Random(1))
        assertEquals(JobStatus.RETRY_WAIT, next.status)
        assertEquals(1_010L, next.availableAt) // 10 + 1000 base (no jitter)
        assertEquals(FailureCategory.TRANSIENT, next.lastErrorCategory)
    }

    @Test
    fun `permanent failure goes straight to dead letter`() {
        val running = JobProcessorLogic.lease(job(), 0, 1_000)!!
        val out = JobProcessorLogic.Outcome.Failure(FailureCategory.PERMANENT, "400")
        val next = JobProcessorLogic.complete(running, out, now = 10, policy = policy)
        assertEquals(JobStatus.DEAD_LETTER, next.status)
        assertTrue(next.isTerminal)
    }

    @Test
    fun `exhausting attempts dead-letters the job`() {
        // attempt starts at 2, lease -> 3 which equals maxAttempts so no retry remains.
        val running = JobProcessorLogic.lease(job(attempt = 2), 0, 1_000)!!
        val out = JobProcessorLogic.Outcome.Failure(FailureCategory.TRANSIENT, "timeout")
        val next = JobProcessorLogic.complete(running, out, now = 10, policy = policy)
        assertEquals(JobStatus.DEAD_LETTER, next.status)
    }

    @Test
    fun `rate limited failure respects retry-after`() {
        val running = JobProcessorLogic.lease(job(), 0, 1_000)!!
        val out = JobProcessorLogic.Outcome.Failure(FailureCategory.RATE_LIMITED, "429", retryAfterMillis = 60_000)
        val next = JobProcessorLogic.complete(running, out, now = 10, policy = policy)
        assertEquals(JobStatus.RETRY_WAIT, next.status)
        assertEquals(60_010L, next.availableAt)
    }

    @Test
    fun `indeterminate outcome on non-idempotent job is dead-lettered`() {
        val running = JobProcessorLogic.lease(job(idempotent = false), 0, 1_000)!!
        val out = JobProcessorLogic.Outcome.Failure(FailureCategory.INDETERMINATE, "connection reset mid-response")
        val next = JobProcessorLogic.complete(running, out, now = 10, policy = policy)
        assertEquals(JobStatus.DEAD_LETTER, next.status)
    }

    @Test
    fun `indeterminate outcome on idempotent job is retried`() {
        val running = JobProcessorLogic.lease(job(idempotent = true), 0, 1_000)!!
        val out = JobProcessorLogic.Outcome.Failure(FailureCategory.INDETERMINATE, "connection reset mid-response")
        val next = JobProcessorLogic.complete(running, out, now = 10, policy = policy)
        assertEquals(JobStatus.RETRY_WAIT, next.status)
    }

    @Test
    fun `expired lease on idempotent job is reclaimed for retry`() {
        val running = job(attempt = 1, status = JobStatus.RUNNING, idempotent = true, leaseExpiresAt = 1_000)
        val reclaimed = JobProcessorLogic.reclaimIfExpired(running, now = 2_000, policy = policy, random = Random(1))!!
        assertEquals(JobStatus.RETRY_WAIT, reclaimed.status)
    }

    @Test
    fun `expired lease on non-idempotent job is dead-lettered`() {
        val running = job(attempt = 1, status = JobStatus.RUNNING, idempotent = false, leaseExpiresAt = 1_000)
        val reclaimed = JobProcessorLogic.reclaimIfExpired(running, now = 2_000, policy = policy)!!
        assertEquals(JobStatus.DEAD_LETTER, reclaimed.status)
    }

    @Test
    fun `lease that has not expired is left alone`() {
        val running = job(attempt = 1, status = JobStatus.RUNNING, leaseExpiresAt = 5_000)
        assertNull(JobProcessorLogic.reclaimIfExpired(running, now = 1_000, policy = policy))
    }

    @Test
    fun `cancel is a no-op on terminal jobs`() {
        val done = job(status = JobStatus.SUCCEEDED)
        assertEquals(done, JobProcessorLogic.cancel(done, now = 1))
    }
}
