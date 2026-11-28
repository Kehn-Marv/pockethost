package dev.pockethost.core.supervisor

import dev.pockethost.core.crypto.SecretRedactor
import dev.pockethost.core.lifecycle.RestartController
import dev.pockethost.core.lifecycle.TransitionResult
import dev.pockethost.core.lifecycle.WorkloadEvent
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.lifecycle.WorkloadStateMachine
import dev.pockethost.core.log.LogEntry
import dev.pockethost.core.log.LogLevel
import dev.pockethost.core.log.LogSource
import dev.pockethost.core.manifest.HealthType
import dev.pockethost.core.manifest.Manifest
import dev.pockethost.core.runtime.ExecSpec
import dev.pockethost.core.runtime.ExecutionBackend
import dev.pockethost.core.runtime.OutputLine
import dev.pockethost.core.runtime.PosixSignal
import dev.pockethost.core.runtime.ProcessHandle
import dev.pockethost.core.util.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/**
 * Everything needed to run one deployment of a project.
 */
data class LaunchPlan(
    val deploymentId: String,
    val spec: ExecSpec,
    val manifest: Manifest,
    /** Masks this project's secret values in every captured log line. */
    val redactor: SecretRedactor = SecretRedactor.EMPTY,
    /** Loopback port probed by the health check, resolved from the manifest's named port. */
    val healthPort: Int? = null,
)

/**
 * Observable, persistable state of one workload.
 */
data class WorkloadSnapshot(
    val projectId: String,
    val state: WorkloadState,
    val pid: Long? = null,
    val deploymentId: String? = null,
    /** Automatic restarts performed in the current run. */
    val restartCount: Int = 0,
    val lastExitCode: Int? = null,
    val lastError: String? = null,
    val startedAt: Long? = null,
    val nextRetryAt: Long? = null,
    val rssKb: Long? = null,
    val stateSince: Long = 0,
)

/**
 * Receives everything a workload produces. Implementations persist state and logs; they must be
 * fast and must not call back into the controller.
 */
interface WorkloadListener {
    fun onSnapshot(snapshot: WorkloadSnapshot)
    fun onLog(projectId: String, deploymentId: String?, entry: LogEntry)
    fun onEvent(projectId: String, level: LogLevel, kind: String, message: String)
}

/** Resident memory of a process in KiB, or null if unavailable. */
fun interface ProcessMetrics {
    fun rssKb(pid: Long): Long?
}

/**
 * Supervises a single project's workload: launches it, captures and redacts its output, runs health
 * checks, enforces the soft memory limit and maximum runtime, applies the restart policy with
 * jittered back-off, and stops it gracefully.
 *
 * Every state change goes through [WorkloadStateMachine], so illegal transitions are impossible by
 * construction and are reported rather than applied. Only one run loop exists per controller, which
 * is what prevents duplicate instances of a project.
 */
class WorkloadController(
    val projectId: String,
    private val backend: ExecutionBackend,
    private val listener: WorkloadListener,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    private val healthProbe: HealthProbe = SocketHealthProbe(),
    private val metrics: ProcessMetrics? = null,
    private val timing: Timing = Timing(),
    private val random: Random = Random.Default,
) {
    data class Timing(
        val stopGraceMillis: Long = 10_000,
        val startupPollMillis: Long = 500,
        /** With no health check, a process alive this long is considered started. */
        val noHealthSettleMillis: Long = 1_500,
        /** Continuous health needed before the restart budget is refilled. */
        val stableAfterMillis: Long = 60_000,
        val memorySampleMillis: Long = 10_000,
        val memoryStrikes: Int = 3,
        /** Added to the manifest's grace period to bound the startup health window. */
        val startupWindowExtraMillis: Long = 30_000,
        /** How long to wait for stdout/stderr to close after the process exits. */
        val outputDrainMillis: Long = 3_000,
    )

    private val lock = Any()
    private val _state = MutableStateFlow(WorkloadSnapshot(projectId, WorkloadState.STOPPED, stateSince = clock.nowMillis()))
    val state: StateFlow<WorkloadSnapshot> = _state.asStateFlow()

    @Volatile private var runJob: Job? = null
    @Volatile private var currentHandle: ProcessHandle? = null
    @Volatile private var stopRequested = false
    @Volatile private var restartController: RestartController? = null

    val isRunning: Boolean get() = runJob?.isActive == true

    /**
     * Starts the workload. [prepare] runs in the PREPARING state (for example installing
     * dependencies) and returns the plan to launch. Returns false if a run is already active, which
     * is how duplicate instances are prevented.
     */
    fun start(prepare: suspend () -> LaunchPlan): Boolean {
        synchronized(lock) {
            if (runJob?.isActive == true) return false
            stopRequested = false
            // Leave the resting state before returning. A caller that then waits for the workload
            // to settle (a deploy deciding on rollback) must never mistake the previous run's
            // STOPPED or FAILED state for the outcome of this run.
            if (!apply(WorkloadEvent.Deploy)) {
                // From states where Deploy is not legal, go straight to STARTING.
                apply(WorkloadEvent.StartRequested)
            }
            val job = scope.launch { runWithPreparation(prepare) }
            runJob = job
            return true
        }
    }

    /** Convenience for starting with an already-prepared plan. */
    fun start(plan: LaunchPlan): Boolean = start { plan }

    /**
     * Stops the workload gracefully: SIGTERM, then SIGKILL after the grace period. Waits until the
     * run loop has finished, so when this returns no process for this project remains.
     */
    suspend fun stop(reason: String = "Stop requested") {
        stopRequested = true
        val handle = currentHandle
        if (handle != null && state.value.state == WorkloadState.PAUSED) {
            handle.signal(PosixSignal.SIGCONT) // a stopped process cannot act on SIGTERM
        }
        val wasActive = state.value.state.isActive || state.value.state == WorkloadState.RETRY_WAIT
        apply(WorkloadEvent.StopRequested)
        if (wasActive) systemLog(LogLevel.INFO, reason)

        if (handle != null) {
            handle.terminate(timing.stopGraceMillis)
            runJob?.join()
        } else {
            runJob?.let {
                it.cancel()
                it.join()
            }
        }
        if (state.value.state == WorkloadState.STOPPING) apply(WorkloadEvent.Stopped)
    }

    /** Freezes the process with SIGSTOP. Returns false if not in a pausable state. */
    fun pause(): Boolean {
        val handle = currentHandle ?: return false
        if (!WorkloadStateMachine.canApply(state.value.state, WorkloadEvent.PauseRequested)) return false
        if (!handle.signal(PosixSignal.SIGSTOP)) return false
        apply(WorkloadEvent.PauseRequested)
        systemLog(LogLevel.INFO, "Paused (SIGSTOP); memory and sockets are retained")
        return true
    }

    /** Resumes a paused process with SIGCONT. */
    fun resume(): Boolean {
        val handle = currentHandle ?: return false
        if (state.value.state != WorkloadState.PAUSED) return false
        if (!handle.signal(PosixSignal.SIGCONT)) return false
        apply(WorkloadEvent.ResumeRequested)
        systemLog(LogLevel.INFO, "Resumed (SIGCONT)")
        return true
    }

    // region run loop

    private suspend fun runWithPreparation(prepare: suspend () -> LaunchPlan) {
        try {
            // start() has already moved the state out of rest (PREPARING or STARTING).
            val plan = try {
                prepare()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: e::class.simpleName ?: "preparation failed"
                update { it.copy(lastError = msg) }
                systemLog(LogLevel.ERROR, "Preparation failed: $msg")
                listener.onEvent(projectId, LogLevel.ERROR, "prepare_failed", msg)
                apply(WorkloadEvent.PrepareFailed(msg))
                return
            }
            if (stopRequested) return
            if (state.value.state == WorkloadState.PREPARING) apply(WorkloadEvent.PrepareSucceeded)
            update { it.copy(deploymentId = plan.deploymentId, restartCount = 0, lastError = null) }
            runLoop(plan)
        } finally {
            // Never leave an orphaned process behind if the loop is torn down unexpectedly.
            withContext(NonCancellable) {
                currentHandle?.let { if (it.isAlive) it.signal(PosixSignal.SIGKILL) }
                currentHandle = null
                if (state.value.state == WorkloadState.STOPPING) apply(WorkloadEvent.Stopped)
            }
        }
    }

    private suspend fun runLoop(plan: LaunchPlan) {
        val restart = RestartController(plan.manifest.restart, random)
        restartController = restart
        while (!stopRequested) {
            if (state.value.state != WorkloadState.STARTING) {
                if (!apply(WorkloadEvent.StartRequested)) return
            }

            val handle = try {
                backend.launch(plan.spec)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = "Failed to launch: ${e.message ?: e::class.simpleName}"
                systemLog(LogLevel.ERROR, msg)
                update { it.copy(lastError = msg) }
                null
            }

            val exitCode: Int = if (handle == null) {
                LAUNCH_FAILURE_EXIT
            } else {
                currentHandle = handle
                val now = clock.nowMillis()
                update { it.copy(pid = handle.pid, startedAt = now, nextRetryAt = null, lastExitCode = null) }
                systemLog(LogLevel.INFO, "Started process pid=${handle.pid}")
                superviseUntilExit(plan, handle, restart)
            }

            currentHandle = null
            update { it.copy(pid = null, lastExitCode = exitCode, rssKb = null) }

            if (stopRequested) {
                systemLog(LogLevel.INFO, "Stopped (${describeExit(exitCode)})")
                if (state.value.state == WorkloadState.STOPPING) apply(WorkloadEvent.Stopped)
                return
            }

            systemLog(if (exitCode == 0) LogLevel.INFO else LogLevel.WARN, "Process exited: ${describeExit(exitCode)}")

            when (val decision = restart.onExit(exitCode)) {
                RestartController.Decision.DoNotRestart -> {
                    if (exitCode == 0) {
                        apply(WorkloadEvent.ProcessCompleted(exitCode))
                    } else {
                        update { it.copy(lastError = describeExit(exitCode)) }
                        listener.onEvent(projectId, LogLevel.ERROR, "crashed", "Exited with ${describeExit(exitCode)}; restart policy is 'never'")
                        apply(WorkloadEvent.ProcessExitedFatal(exitCode))
                    }
                    return
                }

                RestartController.Decision.GiveUp -> {
                    val msg = "Giving up after ${restart.attemptsUsed() - 1} restarts (last ${describeExit(exitCode)})"
                    systemLog(LogLevel.ERROR, msg)
                    update { it.copy(lastError = msg) }
                    listener.onEvent(projectId, LogLevel.ERROR, "crash_loop", msg)
                    apply(WorkloadEvent.ProcessExitedFatal(exitCode))
                    return
                }

                is RestartController.Decision.Restart -> {
                    val at = clock.nowMillis() + decision.delayMillis
                    apply(WorkloadEvent.ProcessExitedWillRetry(exitCode))
                    update { it.copy(restartCount = it.restartCount + 1, nextRetryAt = at, lastError = describeExit(exitCode)) }
                    systemLog(LogLevel.WARN, "Restarting in ${decision.delayMillis / 1000.0}s (attempt ${decision.attempt})")
                    listener.onEvent(projectId, LogLevel.WARN, "restart_scheduled", "Exited with ${describeExit(exitCode)}; restart attempt ${decision.attempt}")
                    delay(decision.delayMillis)
                    if (stopRequested) return
                    if (!apply(WorkloadEvent.RetryTimerFired)) return
                }
            }
        }
    }

    /** Runs the side loops for one process lifetime and returns its exit code. */
    private suspend fun superviseUntilExit(plan: LaunchPlan, handle: ProcessHandle, restart: RestartController): Int = coroutineScope {
        val logs = launch { pumpLogs(plan, handle) }
        val health = launch { healthLoop(plan, handle, restart) }
        val memory = launch { memoryLoop(plan, handle) }
        val runtimeLimit = plan.manifest.resources.maxRuntimeSeconds.takeIf { it > 0 }?.let { seconds ->
            launch {
                delay(seconds * 1000L)
                systemLog(LogLevel.WARN, "Maximum runtime of ${seconds}s reached; terminating")
                handle.terminate(timing.stopGraceMillis)
            }
        }
        val code = handle.awaitExit()
        health.cancel()
        memory.cancel()
        runtimeLimit?.cancel()
        // Output normally completes right after exit, once both pipes drain. A process that
        // escaped supervision (for example one that called setsid) can keep the pipes open
        // forever, so the wait is bounded: a stop or restart must never hang on it.
        if (withTimeoutOrNull(timing.outputDrainMillis) { logs.join() } == null) {
            logs.cancel()
            systemLog(LogLevel.WARN, "Output still open ${timing.outputDrainMillis / 1000}s after exit; a process the workload started may still be running")
        }
        code
    }

    private suspend fun pumpLogs(plan: LaunchPlan, handle: ProcessHandle) {
        handle.output.collect { line ->
            // Redact first: truncating first could cut a secret in half and leave a prefix visible.
            val text = LogClassifier.truncate(plan.redactor.redact(line.text))
            val level = LogClassifier.classify(line.stream, line.text)
            val source = if (line.stream == OutputLine.Stream.STDOUT) LogSource.STDOUT else LogSource.STDERR
            listener.onLog(projectId, plan.deploymentId, LogEntry(line.epochMillis, level, source, text))
        }
    }

    private suspend fun healthLoop(plan: LaunchPlan, handle: ProcessHandle, restart: RestartController) {
        val spec = plan.manifest.health
        val port = plan.healthPort

        if (spec.type == HealthType.NONE || port == null) {
            delay(timing.noHealthSettleMillis)
            if (handle.isAlive) apply(WorkloadEvent.Started)
            delay(timing.stableAfterMillis)
            synchronized(lock) { restart.onStableHealthy() }
            return
        }

        // Startup window: poll until healthy or the window closes.
        val windowMillis = spec.gracePeriodSeconds * 1000L + timing.startupWindowExtraMillis
        val polls = (windowMillis / timing.startupPollMillis).coerceAtLeast(1)
        var healthy = false
        for (i in 0 until polls) {
            if (healthProbe.check(spec, port)) {
                healthy = true
                break
            }
            delay(timing.startupPollMillis)
        }
        if (healthy) {
            apply(WorkloadEvent.Started)
            systemLog(LogLevel.INFO, "Health check passing on port $port")
        } else {
            val msg = "Did not pass its ${spec.type.name.lowercase()} health check on port $port within ${windowMillis / 1000}s"
            systemLog(LogLevel.WARN, msg)
            listener.onEvent(projectId, LogLevel.WARN, "unhealthy", msg)
            apply(WorkloadEvent.HealthDegraded)
        }

        var failures = 0
        var healthyFor = if (healthy) 0L else -1L
        val interval = spec.intervalSeconds * 1000L
        while (true) {
            delay(interval)
            if (state.value.state == WorkloadState.PAUSED) continue
            if (healthProbe.check(spec, port)) {
                failures = 0
                if (state.value.state == WorkloadState.DEGRADED) {
                    apply(WorkloadEvent.HealthRecovered)
                    systemLog(LogLevel.INFO, "Health recovered")
                }
                healthyFor = if (healthyFor < 0) 0 else healthyFor + interval
                if (healthyFor >= timing.stableAfterMillis) synchronized(lock) { restart.onStableHealthy() }
            } else {
                failures++
                healthyFor = -1
                if (failures >= spec.unhealthyThreshold && state.value.state == WorkloadState.RUNNING) {
                    val msg = "Health check failed $failures times in a row"
                    systemLog(LogLevel.WARN, msg)
                    listener.onEvent(projectId, LogLevel.WARN, "unhealthy", msg)
                    apply(WorkloadEvent.HealthDegraded)
                }
            }
        }
    }

    private suspend fun memoryLoop(plan: LaunchPlan, handle: ProcessHandle) {
        val m = metrics ?: return
        val limitKb = plan.manifest.resources.memoryMb.toLong() * 1024
        if (limitKb <= 0) return
        var strikes = 0
        while (true) {
            delay(timing.memorySampleMillis)
            val rss = m.rssKb(handle.pid) ?: continue
            update { it.copy(rssKb = rss) }
            if (rss > limitKb) {
                strikes++
                if (strikes >= timing.memoryStrikes) {
                    val msg = "Using ${rss / 1024} MB, over its ${plan.manifest.resources.memoryMb} MB limit; terminating"
                    systemLog(LogLevel.ERROR, msg)
                    listener.onEvent(projectId, LogLevel.ERROR, "memory_limit", msg)
                    handle.terminate(timing.stopGraceMillis)
                    return
                }
            } else {
                strikes = 0
            }
        }
    }

    // endregion

    // region state helpers

    /** Applies [event] through the state machine. Returns true if the state changed. */
    private fun apply(event: WorkloadEvent): Boolean {
        val snapshot: WorkloadSnapshot
        synchronized(lock) {
            when (val r = WorkloadStateMachine.reduce(_state.value.state, event)) {
                is TransitionResult.Moved -> {
                    snapshot = _state.value.copy(state = r.next, stateSince = clock.nowMillis())
                    _state.value = snapshot
                }
                is TransitionResult.Rejected -> return false
            }
        }
        listener.onSnapshot(snapshot)
        return true
    }

    private fun update(f: (WorkloadSnapshot) -> WorkloadSnapshot) {
        val snapshot: WorkloadSnapshot
        synchronized(lock) {
            snapshot = f(_state.value)
            _state.value = snapshot
        }
        listener.onSnapshot(snapshot)
    }

    private fun systemLog(level: LogLevel, message: String) {
        listener.onLog(projectId, _state.value.deploymentId, LogEntry(clock.nowMillis(), level, LogSource.SYSTEM, message))
    }

    // endregion

    companion object {
        /** Exit code reported when the process could not be launched at all. */
        const val LAUNCH_FAILURE_EXIT = 127

        /** Human-readable exit description, decoding 128+N signal exits. */
        fun describeExit(code: Int): String {
            if (code == LAUNCH_FAILURE_EXIT) return "exit code 127 (could not launch or command not found)"
            if (code > 128) {
                val sig = code - 128
                val name = when (sig) {
                    9 -> "SIGKILL"
                    15 -> "SIGTERM"
                    6 -> "SIGABRT"
                    11 -> "SIGSEGV"
                    2 -> "SIGINT"
                    else -> "signal $sig"
                }
                return "exit code $code (terminated by $name)"
            }
            return "exit code $code"
        }
    }
}
