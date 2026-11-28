package dev.pockethost.jobs

import android.content.Context
import dev.pockethost.core.log.LogLevel
import dev.pockethost.core.reliability.JobEngine
import dev.pockethost.core.reliability.JobType
import dev.pockethost.data.Store
import dev.pockethost.network.ConnectivityMonitor
import dev.pockethost.observability.EventLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the app's durable job engine. Job types are registered by the subsystems that own them
 * (Telegram delivery and replies, Git imports) before [start] is called.
 */
class Jobs(
    private val context: Context,
    private val store: Store,
    private val events: EventLog,
    private val connectivity: ConnectivityMonitor,
    private val scope: CoroutineScope,
) {
    private val types = mutableListOf<JobType>()
    private val recovered = AtomicBoolean(false)

    fun register(type: JobType) {
        check(!engineBuilt) { "register job types before the engine is used" }
        types += type
    }

    @Volatile private var engineBuilt = false

    val engine: JobEngine by lazy {
        engineBuilt = true
        JobEngine(
            store = SqlJobStore(store),
            types = types.toList(),
            scope = scope,
            concurrency = 2,
            networkAvailable = { connectivity.state.value.isOnline },
            onScheduled = { next, needsNet ->
                // Backstop for when the process is not alive to run its own dispatcher.
                if (next != null) runCatching { JobWakeWorker.schedule(context, next, needsNet) }
            },
            onEvent = { job, message ->
                val level = if (job.status == dev.pockethost.core.reliability.JobStatus.DEAD_LETTER) LogLevel.ERROR else LogLevel.WARN
                events.record(job.projectId.takeIf { it.startsWith("prj_") }, level, "job_${job.type}", message)
            },
        )
    }

    /** Crash recovery for jobs; runs once per process. */
    fun recoverIfNeeded() {
        if (recovered.compareAndSet(false, true)) {
            val n = engine.recoverAfterRestart()
            if (n > 0) events.warn(null, "jobs_recovered", "Recovered $n job(s) interrupted by the previous session")
            runCatching { store.pruneFinishedJobs(System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000) }
        }
    }

    @Volatile private var started = false

    fun start() {
        recoverIfNeeded()
        engine.start()
        if (started) return
        started = true
        // Network-bound jobs that waited while offline run as soon as connectivity returns.
        scope.launch { connectivity.state.collect { if (it.isOnline) engine.wake() } }
    }
}
