package dev.pockethost.core.reliability

import dev.pockethost.core.util.Clock
import dev.pockethost.core.util.IdGenerator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/** A job as persisted, with its opaque payload. */
data class StoredJob(val record: JobRecord, val payload: String?)

/**
 * Persistence for the durable queue. The production implementation is the encrypted SQLite store;
 * tests use [InMemoryJobStore]. Implementations must make [compareAndLease] atomic.
 */
interface JobStore {
    /** Inserts unless a job with the same idempotency key exists. Returns true if inserted. */
    fun insertIfAbsent(job: JobRecord, payload: String?): Boolean
    fun due(now: Long, limit: Int): List<StoredJob>
    /** Atomically moves a job to its leased form if it is still in [expected]. */
    fun compareAndLease(leased: JobRecord, expected: JobStatus): Boolean
    fun update(job: JobRecord)
    fun running(): List<JobRecord>
    fun nextAvailableAt(): Long?
    fun get(id: String): StoredJob?
}

/** Executes one job type. Must be safe to run again after a crash if the job is idempotent. */
fun interface JobHandler {
    suspend fun run(job: JobRecord, payload: String?): JobProcessorLogic.Outcome
}

/** Per-type execution rules. */
data class JobType(
    val name: String,
    val handler: JobHandler,
    val retry: RetryPolicy = RetryPolicy.DEFAULT,
    val timeoutMillis: Long = 60_000,
    /** Whether the job can only make progress with network access. */
    val needsNetwork: Boolean = false,
)

/**
 * The durable job processor.
 *
 * The database is the source of truth; nothing lives only in memory. Every state change is written
 * before the next step, a job is leased atomically before it runs (so two workers can never run the
 * same job), and leases left behind by a crashed process are reclaimed on start. Retry and
 * dead-letter decisions are delegated to [JobProcessorLogic], which refuses to blindly retry
 * non-idempotent work whose outcome is unknown.
 */
class JobEngine(
    private val store: JobStore,
    types: List<JobType>,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    private val ids: IdGenerator = IdGenerator(clock),
    private val random: Random = Random.Default,
    private val leaseMillis: Long = 5 * 60_000,
    concurrency: Int = 2,
    /** Returns false while offline; network-bound jobs are then left queued, not failed. */
    private val networkAvailable: () -> Boolean = { true },
    /** Called after each pass with the next due time (or null), e.g. to schedule a WorkManager wake-up. */
    private val onScheduled: (nextAt: Long?, needsNetwork: Boolean) -> Unit = { _, _ -> },
    private val onEvent: (job: JobRecord, message: String) -> Unit = { _, _ -> },
) {
    private val types: Map<String, JobType> = types.associateBy { it.name }
    private val permits = Semaphore(concurrency)
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private val inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var loop: Job? = null

    /**
     * Enqueues a job. Returns false (and enqueues nothing) when [idempotencyKey] was already used,
     * which is how duplicate submissions are suppressed.
     */
    fun submit(
        projectId: String,
        type: String,
        payload: String? = null,
        idempotencyKey: String? = null,
        idempotent: Boolean = false,
        delayMillis: Long = 0,
    ): Boolean {
        val t = types[type] ?: error("unknown job type $type")
        val now = clock.nowMillis()
        val record = JobRecord(
            id = ids.newId("job"),
            projectId = projectId,
            type = type,
            idempotencyKey = idempotencyKey,
            idempotent = idempotent,
            maxAttempts = t.retry.maxAttempts,
            createdAt = now,
            availableAt = now + delayMillis,
        )
        val inserted = store.insertIfAbsent(record, payload)
        if (inserted) wake()
        return inserted
    }

    fun wake() {
        wakeups.trySend(Unit)
    }

    /**
     * Crash recovery: every job still RUNNING when this process starts was leased by a process that
     * no longer exists. Each is routed through the normal failure path as an interrupted attempt.
     */
    fun recoverAfterRestart(): Int {
        val now = clock.nowMillis()
        var n = 0
        for (job in store.running()) {
            val expired = job.copy(leaseExpiresAt = now) // force-expire: the owner is gone
            val policy = types[job.type]?.retry ?: RetryPolicy.DEFAULT
            JobProcessorLogic.reclaimIfExpired(expired, now, policy, random)?.let {
                store.update(it)
                onEvent(it, if (it.status == JobStatus.DEAD_LETTER) "Interrupted by app restart; not retried because it is not safe to repeat" else "Interrupted by app restart; will retry")
                n++
            }
        }
        return n
    }

    /** Starts the event-driven dispatcher: it sleeps until a job is submitted or becomes due. */
    fun start() {
        if (loop?.isActive == true) return
        loop = scope.launch {
            while (isActive) {
                val next = runDue()
                val now = clock.nowMillis()
                val waitMs = when {
                    next == null -> 60_000L
                    else -> (next - now).coerceIn(50L, 60_000L)
                }
                withTimeoutOrNull(waitMs) { wakeups.receive() }
            }
        }
    }

    fun stop() {
        loop?.cancel()
        loop = null
    }

    /**
     * Runs every job that is due now (bounded by the concurrency limit) and returns the time the next
     * job becomes due. Used by the dispatcher and by background wake-ups (WorkManager).
     */
    suspend fun runDue(maxJobs: Int = 100): Long? {
        coroutineScope {
            val now = clock.nowMillis()
            val online = networkAvailable()
            for (stored in store.due(now, maxJobs)) {
                val type = types[stored.record.type] ?: continue
                if (type.needsNetwork && !online) continue
                if (!inFlight.add(stored.record.id)) continue
                launch {
                    try {
                        permits.withPermit { execute(stored, type) }
                    } finally {
                        inFlight.remove(stored.record.id)
                    }
                }
            }
        }
        val next = store.nextAvailableAt()
        val anyNetworkJobs = types.values.any { it.needsNetwork }
        onScheduled(next, anyNetworkJobs)
        return next
    }

    private suspend fun execute(stored: StoredJob, type: JobType) {
        val now = clock.nowMillis()
        val expected = stored.record.status
        val leased = JobProcessorLogic.lease(stored.record, now, leaseMillis) ?: return
        if (!store.compareAndLease(leased, expected)) return // another worker won the race

        val outcome = try {
            withTimeout(type.timeoutMillis) { type.handler.run(leased, stored.payload) }
        } catch (e: TimeoutCancellationException) {
            // The work may have partly happened; only idempotent work may be repeated.
            JobProcessorLogic.Outcome.Failure(
                if (leased.idempotent) FailureCategory.TRANSIENT else FailureCategory.INDETERMINATE,
                "timed out after ${type.timeoutMillis / 1000}s",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            JobProcessorLogic.Outcome.Failure(
                if (leased.idempotent) FailureCategory.TRANSIENT else FailureCategory.INDETERMINATE,
                "${e::class.simpleName}: ${e.message ?: "no message"}",
            )
        }

        val done = JobProcessorLogic.complete(leased, outcome, clock.nowMillis(), type.retry, random)
        store.update(done)
        when (done.status) {
            JobStatus.DEAD_LETTER -> onEvent(done, "Gave up after ${done.attempt} attempt(s): ${done.lastError}")
            JobStatus.RETRY_WAIT -> onEvent(done, "Attempt ${done.attempt} failed (${done.lastErrorCategory?.name?.lowercase()}): ${done.lastError}; retrying")
            else -> Unit
        }
    }

    /** Moves a dead-lettered or waiting job back to the queue for an immediate attempt. */
    fun retryNow(jobId: String): Boolean {
        val stored = store.get(jobId) ?: return false
        val r = stored.record
        if (r.status != JobStatus.DEAD_LETTER && r.status != JobStatus.RETRY_WAIT) return false
        store.update(r.copy(status = JobStatus.PENDING, attempt = 0, availableAt = clock.nowMillis(), completedAt = null))
        wake()
        return true
    }

    fun cancel(jobId: String): Boolean {
        val stored = store.get(jobId) ?: return false
        if (stored.record.isTerminal || stored.record.status == JobStatus.RUNNING) return false
        store.update(JobProcessorLogic.cancel(stored.record, clock.nowMillis()))
        return true
    }
}

/** Thread-safe in-memory [JobStore] for tests and for hosts without a database. */
class InMemoryJobStore : JobStore {
    private val jobs = LinkedHashMap<String, StoredJob>()
    private val keys = HashSet<String>()

    @Synchronized
    override fun insertIfAbsent(job: JobRecord, payload: String?): Boolean {
        job.idempotencyKey?.let { if (!keys.add(it)) return false }
        jobs[job.id] = StoredJob(job, payload)
        return true
    }

    @Synchronized
    override fun due(now: Long, limit: Int): List<StoredJob> =
        jobs.values.filter { it.record.isDispatchable(now) }.sortedBy { it.record.availableAt }.take(limit)

    @Synchronized
    override fun compareAndLease(leased: JobRecord, expected: JobStatus): Boolean {
        val current = jobs[leased.id] ?: return false
        if (current.record.status != expected) return false
        jobs[leased.id] = current.copy(record = leased)
        return true
    }

    @Synchronized
    override fun update(job: JobRecord) {
        val current = jobs[job.id] ?: return
        jobs[job.id] = current.copy(record = job)
    }

    @Synchronized
    override fun running(): List<JobRecord> = jobs.values.map { it.record }.filter { it.status == JobStatus.RUNNING }

    @Synchronized
    override fun nextAvailableAt(): Long? =
        jobs.values.map { it.record }.filter { it.status == JobStatus.PENDING || it.status == JobStatus.RETRY_WAIT }.minOfOrNull { it.availableAt }

    @Synchronized
    override fun get(id: String): StoredJob? = jobs[id]

    @Synchronized
    fun all(): List<JobRecord> = jobs.values.map { it.record }
}
