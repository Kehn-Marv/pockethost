package dev.pockethost.core.lifecycle

/**
 * Result of attempting to apply an event to a state.
 */
sealed interface TransitionResult {
    /** The event was valid and produced [next]. */
    data class Moved(val from: WorkloadState, val event: WorkloadEvent, val next: WorkloadState) :
        TransitionResult

    /** The event is not legal from the current state. The state is unchanged. */
    data class Rejected(val from: WorkloadState, val event: WorkloadEvent, val reason: String) :
        TransitionResult
}

/**
 * The single source of truth for legal workload lifecycle transitions.
 *
 * This is pure logic with no Android or IO dependencies so it can be exhaustively unit tested on
 * the host JVM. The supervisor calls [reduce] for every event and persists the resulting state
 * before acting on it.
 */
object WorkloadStateMachine {

    /**
     * Apply [event] to [state]. Returns [TransitionResult.Moved] with the next state when the
     * transition is legal, or [TransitionResult.Rejected] (leaving the state unchanged) otherwise.
     */
    fun reduce(state: WorkloadState, event: WorkloadEvent): TransitionResult {
        val next = nextOrNull(state, event)
        return if (next == null) {
            TransitionResult.Rejected(
                state,
                event,
                "Event ${event::class.simpleName} is not valid from $state",
            )
        } else {
            TransitionResult.Moved(state, event, next)
        }
    }

    /**
     * Convenience wrapper that returns the next state or throws [IllegalStateException] for an
     * illegal transition. Prefer [reduce] in supervisor code so rejections can be logged.
     */
    fun next(state: WorkloadState, event: WorkloadEvent): WorkloadState =
        when (val r = reduce(state, event)) {
            is TransitionResult.Moved -> r.next
            is TransitionResult.Rejected -> throw IllegalStateException(r.reason)
        }

    /** True if [event] would be accepted from [state]. */
    fun canApply(state: WorkloadState, event: WorkloadEvent): Boolean =
        nextOrNull(state, event) != null

    /** The set of states reachable from [state] via any single legal event. */
    fun reachableFrom(state: WorkloadState): Set<WorkloadState> =
        allEvents.mapNotNull { nextOrNull(state, it) }.toSet()

    private fun nextOrNull(state: WorkloadState, event: WorkloadEvent): WorkloadState? =
        when (state) {
            WorkloadState.CREATED -> when (event) {
                WorkloadEvent.Deploy -> WorkloadState.PREPARING
                WorkloadEvent.StopRequested -> WorkloadState.STOPPED
                else -> null
            }

            WorkloadState.PREPARING -> when (event) {
                WorkloadEvent.PrepareSucceeded -> WorkloadState.STARTING
                is WorkloadEvent.PrepareFailed -> WorkloadState.FAILED
                WorkloadEvent.StopRequested -> WorkloadState.STOPPING
                else -> null
            }

            WorkloadState.STARTING -> when (event) {
                WorkloadEvent.Started -> WorkloadState.RUNNING
                // Process is up but never passed its health check within the startup window.
                WorkloadEvent.HealthDegraded -> WorkloadState.DEGRADED
                is WorkloadEvent.ProcessExitedWillRetry -> WorkloadState.RETRY_WAIT
                is WorkloadEvent.ProcessExitedFatal -> WorkloadState.FAILED
                is WorkloadEvent.ProcessCompleted -> WorkloadState.STOPPED
                WorkloadEvent.StopRequested -> WorkloadState.STOPPING
                else -> null
            }

            WorkloadState.RUNNING -> when (event) {
                WorkloadEvent.HealthDegraded -> WorkloadState.DEGRADED
                WorkloadEvent.PauseRequested -> WorkloadState.PAUSED
                is WorkloadEvent.ProcessExitedWillRetry -> WorkloadState.RETRY_WAIT
                is WorkloadEvent.ProcessExitedFatal -> WorkloadState.FAILED
                is WorkloadEvent.ProcessCompleted -> WorkloadState.STOPPED
                WorkloadEvent.StopRequested -> WorkloadState.STOPPING
                else -> null
            }

            WorkloadState.DEGRADED -> when (event) {
                WorkloadEvent.HealthRecovered -> WorkloadState.RUNNING
                WorkloadEvent.PauseRequested -> WorkloadState.PAUSED
                is WorkloadEvent.ProcessExitedWillRetry -> WorkloadState.RETRY_WAIT
                is WorkloadEvent.ProcessExitedFatal -> WorkloadState.FAILED
                is WorkloadEvent.ProcessCompleted -> WorkloadState.STOPPED
                WorkloadEvent.StopRequested -> WorkloadState.STOPPING
                else -> null
            }

            WorkloadState.PAUSED -> when (event) {
                // Health is re-evaluated after resume; the health loop moves it to DEGRADED if needed.
                WorkloadEvent.ResumeRequested -> WorkloadState.RUNNING
                WorkloadEvent.StopRequested -> WorkloadState.STOPPING
                is WorkloadEvent.ProcessExitedWillRetry -> WorkloadState.RETRY_WAIT
                is WorkloadEvent.ProcessExitedFatal -> WorkloadState.FAILED
                is WorkloadEvent.ProcessCompleted -> WorkloadState.STOPPED
                else -> null
            }

            WorkloadState.STOPPING -> when (event) {
                WorkloadEvent.Stopped -> WorkloadState.STOPPED
                // A process can die on its own while we are asking it to stop; that is still a
                // clean stop from the user's perspective.
                is WorkloadEvent.ProcessExitedFatal -> WorkloadState.STOPPED
                is WorkloadEvent.ProcessExitedWillRetry -> WorkloadState.STOPPED
                is WorkloadEvent.ProcessCompleted -> WorkloadState.STOPPED
                else -> null
            }

            WorkloadState.RETRY_WAIT -> when (event) {
                WorkloadEvent.RetryTimerFired -> WorkloadState.STARTING
                WorkloadEvent.MaxRetriesExceeded -> WorkloadState.FAILED
                WorkloadEvent.StopRequested -> WorkloadState.STOPPED
                else -> null
            }

            WorkloadState.STOPPED -> when (event) {
                WorkloadEvent.Deploy -> WorkloadState.PREPARING
                WorkloadEvent.StartRequested -> WorkloadState.STARTING
                else -> null
            }

            WorkloadState.FAILED -> when (event) {
                WorkloadEvent.Deploy -> WorkloadState.PREPARING
                WorkloadEvent.StartRequested -> WorkloadState.STARTING
                WorkloadEvent.StopRequested -> WorkloadState.STOPPED
                else -> null
            }
        }

    private val allEvents: List<WorkloadEvent> = listOf(
        WorkloadEvent.Deploy,
        WorkloadEvent.PrepareSucceeded,
        WorkloadEvent.PrepareFailed("x"),
        WorkloadEvent.StartRequested,
        WorkloadEvent.Started,
        WorkloadEvent.HealthDegraded,
        WorkloadEvent.HealthRecovered,
        WorkloadEvent.ProcessExitedWillRetry(1),
        WorkloadEvent.ProcessExitedFatal(1),
        WorkloadEvent.ProcessCompleted(0),
        WorkloadEvent.RetryTimerFired,
        WorkloadEvent.MaxRetriesExceeded,
        WorkloadEvent.StopRequested,
        WorkloadEvent.Stopped,
        WorkloadEvent.PauseRequested,
        WorkloadEvent.ResumeRequested,
    )
}
