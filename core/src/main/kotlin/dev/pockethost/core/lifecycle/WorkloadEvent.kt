package dev.pockethost.core.lifecycle

/**
 * Events that drive workload lifecycle transitions.
 *
 * Events are produced by the supervisor, the health monitor, the restart scheduler, and the user.
 * They are the only legal way to change a [WorkloadState]; see [WorkloadStateMachine].
 */
sealed interface WorkloadEvent {
    /** User (or a redeploy) asked to bring the workload up from a resting state. */
    data object Deploy : WorkloadEvent

    /** Preparation (asset/dependency/working-directory setup) completed successfully. */
    data object PrepareSucceeded : WorkloadEvent

    /** Preparation failed; [reason] is a short, non-sensitive description. */
    data class PrepareFailed(val reason: String) : WorkloadEvent

    /** The process has been launched and we are waiting for it to become healthy. */
    data object StartRequested : WorkloadEvent

    /** The process reported healthy (or has no health check and is simply running). */
    data object Started : WorkloadEvent

    /** A health check started failing while the process is up. */
    data object HealthDegraded : WorkloadEvent

    /** A previously degraded process is healthy again. */
    data object HealthRecovered : WorkloadEvent

    /** The process exited unexpectedly and the restart policy will schedule a retry. */
    data class ProcessExitedWillRetry(val exitCode: Int) : WorkloadEvent

    /** The process exited and no further automatic retry will be attempted. */
    data class ProcessExitedFatal(val exitCode: Int) : WorkloadEvent

    /**
     * The process finished on its own and its restart policy does not call for a restart (for
     * example a clean exit under `on-failure`). This is a normal completion, not a failure.
     */
    data class ProcessCompleted(val exitCode: Int) : WorkloadEvent

    /** The retry back-off timer elapsed; the scheduler is launching the next attempt. */
    data object RetryTimerFired : WorkloadEvent

    /** The configured maximum number of restart attempts has been exhausted. */
    data object MaxRetriesExceeded : WorkloadEvent

    /** User (or the resource manager) asked to stop the workload. */
    data object StopRequested : WorkloadEvent

    /** Graceful termination finished. */
    data object Stopped : WorkloadEvent

    /** User asked to freeze the running process (SIGSTOP). */
    data object PauseRequested : WorkloadEvent

    /** User asked to resume a frozen process (SIGCONT). */
    data object ResumeRequested : WorkloadEvent
}
