package dev.pockethost.core.lifecycle

/**
 * The lifecycle states a deployed workload can occupy.
 *
 * The supervisor is the only component allowed to drive these transitions, and it must do so
 * through [WorkloadStateMachine] so that every transition is validated. Persisting the current
 * state (see the reliability layer) lets the supervisor reconcile reality after a process or
 * device restart.
 */
enum class WorkloadState {
    /** The deployment record exists but nothing has been prepared yet. */
    CREATED,

    /** Runtime is being prepared: assets extracted, dependencies installed, working dir laid out. */
    PREPARING,

    /** Preparation finished; the process is being launched but has not reported healthy yet. */
    STARTING,

    /** The process is up and passing health checks (or has no health check configured). */
    RUNNING,

    /** The process is up but failing its health check. It is still given a chance to recover. */
    DEGRADED,

    /** A stop was requested and the process is being terminated gracefully. */
    STOPPING,

    /** The workload is not running. This is a clean, expected resting state. */
    STOPPED,

    /** The workload stopped because of an error and will not be retried automatically. */
    FAILED,

    /** The workload exited and the restart policy scheduled a future retry attempt. */
    RETRY_WAIT,

    /**
     * The process is frozen with SIGSTOP. It keeps its memory and open sockets but executes nothing
     * until resumed with SIGCONT. Health checks are suspended while paused.
     */
    PAUSED;

    /** States in which a process (or process-preparation work) is actively consuming resources. */
    val isActive: Boolean
        get() = this == PREPARING || this == STARTING || this == RUNNING ||
            this == DEGRADED || this == STOPPING || this == PAUSED

    /** States from which no further automatic progress happens without an external command. */
    val isResting: Boolean
        get() = this == CREATED || this == STOPPED || this == FAILED

    /** True while the workload should be counted as "serving" for status reporting. */
    val isServing: Boolean
        get() = this == RUNNING || this == DEGRADED
}
