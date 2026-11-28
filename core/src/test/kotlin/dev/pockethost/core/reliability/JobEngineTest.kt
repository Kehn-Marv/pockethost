package dev.pockethost.core.reliability

import dev.pockethost.core.util.MutableClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class JobEngineTest {

    private val clock = MutableClock(1_000_000)
    private val noJitter = RetryPolicy(maxAttempts = 4, baseDelayMillis = 1_000, maxDelayMillis = 10_000, jitter = RetryPolicy.Jitter.NONE)

    private fun TestScope.engine(
        store: JobStore,
        vararg types: JobType,
        online: () -> Boolean = { true },
        concurrency: Int = 2,
    ) = JobEngine(store, types.toList(), backgroundScope, clock = clock, random = Random(1), concurrency = concurrency, networkAvailable = online)

    @Test
    fun `duplicate submissions with the same idempotency key are suppressed`() = runTest {
        val store = InMemoryJobStore()
        val runs = AtomicInteger()
        val e = engine(store, JobType("t", { _, _ -> runs.incrementAndGet(); JobProcessorLogic.Outcome.Success }))
        assertTrue(e.submit("p", "t", idempotencyKey = "update-42"))
        assertFalse(e.submit("p", "t", idempotencyKey = "update-42"))
        e.runDue()
        assertEquals(1, runs.get())
        assertEquals(1, store.all().size)
    }

    @Test
    fun `successful job completes`() = runTest {
        val store = InMemoryJobStore()
        val e = engine(store, JobType("t", { _, payload -> assertEquals("hello", payload); JobProcessorLogic.Outcome.Success }))
        e.submit("p", "t", payload = "hello")
        e.runDue()
        assertEquals(JobStatus.SUCCEEDED, store.all().single().status)
    }

    @Test
    fun `transient failures are retried with backoff until success`() = runTest {
        val store = InMemoryJobStore()
        val attempts = AtomicInteger()
        val e = engine(store, JobType("t", { _, _ ->
            if (attempts.incrementAndGet() < 3) JobProcessorLogic.Outcome.Failure(FailureCategory.TRANSIENT, "connection reset")
            else JobProcessorLogic.Outcome.Success
        }, retry = noJitter))
        e.submit("p", "t", idempotent = true)
        e.runDue()
        assertEquals(JobStatus.RETRY_WAIT, store.all().single().status)
        e.runDue() // not due yet: back-off holds it
        assertEquals(1, attempts.get())
        clock.advanceBy(1_000); e.runDue()
        clock.advanceBy(2_000); e.runDue()
        assertEquals(3, attempts.get())
        assertEquals(JobStatus.SUCCEEDED, store.all().single().status)
    }

    @Test
    fun `permanent failure goes to the dead letter queue and can be retried by the user`() = runTest {
        val store = InMemoryJobStore()
        var fail = true
        val e = engine(store, JobType("t", { _, _ ->
            if (fail) JobProcessorLogic.Outcome.Failure(FailureCategory.PERMANENT, "HTTP 400") else JobProcessorLogic.Outcome.Success
        }, retry = noJitter))
        e.submit("p", "t")
        e.runDue()
        val job = store.all().single()
        assertEquals(JobStatus.DEAD_LETTER, job.status)
        fail = false
        assertTrue(e.retryNow(job.id))
        e.runDue()
        assertEquals(JobStatus.SUCCEEDED, store.all().single().status)
    }

    @Test
    fun `retry-after from the server is honoured`() = runTest {
        val store = InMemoryJobStore()
        val attempts = AtomicInteger()
        val e = engine(store, JobType("t", { _, _ ->
            if (attempts.incrementAndGet() == 1) JobProcessorLogic.Outcome.Failure(FailureCategory.RATE_LIMITED, "429", retryAfterMillis = 30_000)
            else JobProcessorLogic.Outcome.Success
        }, retry = noJitter))
        e.submit("p", "t")
        e.runDue()
        clock.advanceBy(29_000); e.runDue()
        assertEquals("must wait for Retry-After", 1, attempts.get())
        clock.advanceBy(1_000); e.runDue()
        assertEquals(2, attempts.get())
    }

    @Test
    fun `non-idempotent job that throws is not retried`() = runTest {
        val store = InMemoryJobStore()
        val attempts = AtomicInteger()
        val e = engine(store, JobType("t", { _, _ -> attempts.incrementAndGet(); throw java.io.IOException("socket closed mid-response") }, retry = noJitter))
        e.submit("p", "t", idempotent = false)
        e.runDue()
        clock.advanceBy(60_000); e.runDue()
        assertEquals(1, attempts.get())
        assertEquals(JobStatus.DEAD_LETTER, store.all().single().status)
        assertEquals(FailureCategory.INDETERMINATE, store.all().single().lastErrorCategory)
    }

    @Test
    fun `timed-out job is retried only when idempotent`() = runTest {
        val store = InMemoryJobStore()
        val slow = JobHandler { _, _ -> delay(10_000); JobProcessorLogic.Outcome.Success }
        val e = engine(store, JobType("t", slow, retry = noJitter, timeoutMillis = 1_000))
        e.submit("p", "t", idempotent = true, idempotencyKey = "a")
        e.submit("p", "t", idempotent = false, idempotencyKey = "b")
        e.runDue()
        val byKey = store.all().associateBy { it.idempotencyKey }
        assertEquals(JobStatus.RETRY_WAIT, byKey["a"]!!.status)
        assertEquals(JobStatus.DEAD_LETTER, byKey["b"]!!.status)
    }

    @Test
    fun `network jobs wait while offline instead of burning attempts`() = runTest {
        val store = InMemoryJobStore()
        var online = false
        val runs = AtomicInteger()
        val e = engine(store, JobType("net", { _, _ -> runs.incrementAndGet(); JobProcessorLogic.Outcome.Success }, needsNetwork = true), online = { online })
        e.submit("p", "net")
        e.runDue()
        assertEquals(0, runs.get())
        assertEquals(JobStatus.PENDING, store.all().single().status)
        assertEquals(0, store.all().single().attempt)
        online = true
        e.runDue()
        assertEquals(1, runs.get())
    }

    @Test
    fun `jobs left running by a crashed process are recovered`() = runTest {
        val store = InMemoryJobStore()
        // Simulate a previous process that leased two jobs and died.
        val idem = JobRecord("j1", "p", "t", idempotent = true, status = JobStatus.RUNNING, attempt = 1, createdAt = 0, leaseExpiresAt = clock.nowMillis() + 999_999)
        val nonIdem = JobRecord("j2", "p", "t", idempotent = false, status = JobStatus.RUNNING, attempt = 1, createdAt = 0, leaseExpiresAt = clock.nowMillis() + 999_999)
        store.insertIfAbsent(idem, null)
        store.insertIfAbsent(nonIdem, null)
        val e = engine(store, JobType("t", { _, _ -> JobProcessorLogic.Outcome.Success }, retry = noJitter))
        assertEquals(2, e.recoverAfterRestart())
        assertEquals(JobStatus.RETRY_WAIT, store.get("j1")!!.record.status)
        assertEquals(JobStatus.DEAD_LETTER, store.get("j2")!!.record.status)
        clock.advanceBy(5_000)
        e.runDue()
        assertEquals(JobStatus.SUCCEEDED, store.get("j1")!!.record.status)
    }

    @Test
    fun `a job can only be leased once even with concurrent workers`() = runTest {
        val store = InMemoryJobStore()
        val runs = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val handler = JobHandler { _, _ -> runs.incrementAndGet(); gate.await(); JobProcessorLogic.Outcome.Success }
        val a = engine(store, JobType("t", handler), concurrency = 4)
        val b = engine(store, JobType("t", handler), concurrency = 4)
        a.submit("p", "t")
        val ra = launch { a.runDue() }
        val rb = launch { b.runDue() }
        runCurrent()
        gate.complete(Unit)
        ra.join(); rb.join()
        assertEquals("exactly one worker may run the job", 1, runs.get())
    }

    @Test
    fun `dispatcher wakes immediately on submit`() = runTest {
        val store = InMemoryJobStore()
        val done = CompletableDeferred<Unit>()
        val e = engine(store, JobType("t", { _, _ -> done.complete(Unit); JobProcessorLogic.Outcome.Success }))
        e.start()
        runCurrent()
        e.submit("p", "t")
        runCurrent()
        assertTrue(done.isCompleted)
        e.stop()
    }
}
