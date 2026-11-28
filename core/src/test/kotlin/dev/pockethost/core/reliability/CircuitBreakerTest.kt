package dev.pockethost.core.reliability

import dev.pockethost.core.util.MutableClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CircuitBreakerTest {

    @Test
    fun `opens after threshold consecutive failures`() {
        val clock = MutableClock(0)
        val cb = CircuitBreaker(failureThreshold = 3, openDurationMillis = 1_000, clock = clock)
        assertEquals(CircuitBreaker.State.CLOSED, cb.currentState())
        cb.recordFailure()
        cb.recordFailure()
        assertEquals(CircuitBreaker.State.CLOSED, cb.currentState())
        cb.recordFailure()
        assertEquals(CircuitBreaker.State.OPEN, cb.currentState())
        assertFalse(cb.allowRequest())
    }

    @Test
    fun `a success resets the failure count`() {
        val clock = MutableClock(0)
        val cb = CircuitBreaker(failureThreshold = 3, openDurationMillis = 1_000, clock = clock)
        cb.recordFailure()
        cb.recordFailure()
        cb.recordSuccess()
        cb.recordFailure()
        cb.recordFailure()
        assertEquals(CircuitBreaker.State.CLOSED, cb.currentState())
    }

    @Test
    fun `moves to half-open after the open window then closes on success`() {
        val clock = MutableClock(0)
        val cb = CircuitBreaker(failureThreshold = 1, openDurationMillis = 1_000, clock = clock)
        cb.recordFailure()
        assertEquals(CircuitBreaker.State.OPEN, cb.currentState())

        clock.advanceBy(1_000)
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.currentState())
        assertTrue("first trial call allowed", cb.allowRequest())
        assertFalse("concurrent trial call blocked", cb.allowRequest())

        cb.recordSuccess()
        assertEquals(CircuitBreaker.State.CLOSED, cb.currentState())
        assertTrue(cb.allowRequest())
    }

    @Test
    fun `half-open failure re-opens the circuit`() {
        val clock = MutableClock(0)
        val cb = CircuitBreaker(failureThreshold = 1, openDurationMillis = 1_000, clock = clock)
        cb.recordFailure()
        clock.advanceBy(1_500)
        assertEquals(CircuitBreaker.State.HALF_OPEN, cb.currentState())
        assertTrue(cb.allowRequest())
        cb.recordFailure()
        assertEquals(CircuitBreaker.State.OPEN, cb.currentState())
        assertFalse(cb.allowRequest())
    }
}
