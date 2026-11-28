package dev.pockethost.core.lifecycle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkloadStateMachineTest {

    @Test
    fun `happy path from created to running`() {
        var state = WorkloadState.CREATED
        state = WorkloadStateMachine.next(state, WorkloadEvent.Deploy)
        assertEquals(WorkloadState.PREPARING, state)
        state = WorkloadStateMachine.next(state, WorkloadEvent.PrepareSucceeded)
        assertEquals(WorkloadState.STARTING, state)
        state = WorkloadStateMachine.next(state, WorkloadEvent.Started)
        assertEquals(WorkloadState.RUNNING, state)
    }

    @Test
    fun `crash with retry goes through retry wait back to running`() {
        var state = WorkloadState.RUNNING
        state = WorkloadStateMachine.next(state, WorkloadEvent.ProcessExitedWillRetry(137))
        assertEquals(WorkloadState.RETRY_WAIT, state)
        state = WorkloadStateMachine.next(state, WorkloadEvent.RetryTimerFired)
        assertEquals(WorkloadState.STARTING, state)
        state = WorkloadStateMachine.next(state, WorkloadEvent.Started)
        assertEquals(WorkloadState.RUNNING, state)
    }

    @Test
    fun `max retries exceeded ends in failed`() {
        val state = WorkloadStateMachine.next(WorkloadState.RETRY_WAIT, WorkloadEvent.MaxRetriesExceeded)
        assertEquals(WorkloadState.FAILED, state)
    }

    @Test
    fun `degraded can recover or be stopped`() {
        assertEquals(
            WorkloadState.RUNNING,
            WorkloadStateMachine.next(WorkloadState.DEGRADED, WorkloadEvent.HealthRecovered),
        )
        assertEquals(
            WorkloadState.STOPPING,
            WorkloadStateMachine.next(WorkloadState.DEGRADED, WorkloadEvent.StopRequested),
        )
    }

    @Test
    fun `process dying while stopping is still a clean stop`() {
        assertEquals(
            WorkloadState.STOPPED,
            WorkloadStateMachine.next(WorkloadState.STOPPING, WorkloadEvent.ProcessExitedFatal(1)),
        )
    }

    @Test
    fun `redeploy from failed is allowed`() {
        assertEquals(
            WorkloadState.PREPARING,
            WorkloadStateMachine.next(WorkloadState.FAILED, WorkloadEvent.Deploy),
        )
    }

    @Test
    fun `illegal transition is rejected without changing state`() {
        val result = WorkloadStateMachine.reduce(WorkloadState.STOPPED, WorkloadEvent.HealthDegraded)
        assertTrue(result is TransitionResult.Rejected)
        assertFalse(WorkloadStateMachine.canApply(WorkloadState.STOPPED, WorkloadEvent.HealthDegraded))
    }

    @Test
    fun `illegal transition throws from next`() {
        try {
            WorkloadStateMachine.next(WorkloadState.RUNNING, WorkloadEvent.Deploy)
            throw AssertionError("expected IllegalStateException")
        } catch (expected: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun `every state has at least one escape so nothing is a dead end except resting`() {
        for (state in WorkloadState.entries) {
            val reachable = WorkloadStateMachine.reachableFrom(state)
            if (state.isResting) {
                // Resting states are allowed to require an explicit user command, but CREATED,
                // STOPPED and FAILED all still offer a way forward.
                assertTrue("$state should offer a forward transition", reachable.isNotEmpty())
            } else {
                assertTrue("$state must be escapable", reachable.isNotEmpty())
            }
        }
    }

    @Test
    fun `clean completion is a stop not a failure`() {
        assertEquals(
            WorkloadState.STOPPED,
            WorkloadStateMachine.next(WorkloadState.RUNNING, WorkloadEvent.ProcessCompleted(0)),
        )
    }

    @Test
    fun `starting process that never becomes healthy is degraded`() {
        assertEquals(
            WorkloadState.DEGRADED,
            WorkloadStateMachine.next(WorkloadState.STARTING, WorkloadEvent.HealthDegraded),
        )
    }

    @Test
    fun `serving states are running and degraded only`() {
        val serving = WorkloadState.entries.filter { it.isServing }.toSet()
        assertEquals(setOf(WorkloadState.RUNNING, WorkloadState.DEGRADED), serving)
    }
}
