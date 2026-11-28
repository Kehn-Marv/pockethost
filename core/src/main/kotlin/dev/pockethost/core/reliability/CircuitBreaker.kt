package dev.pockethost.core.reliability

import dev.pockethost.core.util.Clock

/**
 * A three-state circuit breaker that protects a downstream endpoint (a relay, the Telegram API, an
 * origin server) from being hammered while it is clearly unhealthy.
 *
 * - CLOSED: calls flow normally. Consecutive failures are counted.
 * - OPEN: calls are rejected immediately until [openDurationMillis] elapses.
 * - HALF_OPEN: a single trial call is allowed; success closes the circuit, failure re-opens it.
 *
 * The breaker is intentionally synchronous and side-effect free apart from its own state; callers
 * guard it with their own lock if shared across threads.
 */
class CircuitBreaker(
    private val failureThreshold: Int = 5,
    private val openDurationMillis: Long = 30_000,
    private val clock: Clock = Clock.System,
) {
    enum class State { CLOSED, OPEN, HALF_OPEN }

    private var state: State = State.CLOSED
    private var consecutiveFailures: Int = 0
    private var openedAtMillis: Long = 0
    private var halfOpenInFlight: Boolean = false

    init {
        require(failureThreshold >= 1)
        require(openDurationMillis >= 0)
    }

    fun currentState(): State = stateFor(clock.nowMillis())

    /**
     * Whether a call may proceed right now. In HALF_OPEN this returns true for exactly one trial
     * call and false for concurrent attempts until that trial reports back.
     */
    fun allowRequest(): Boolean {
        val now = clock.nowMillis()
        return when (stateFor(now)) {
            State.CLOSED -> true
            State.OPEN -> false
            State.HALF_OPEN -> {
                if (halfOpenInFlight) {
                    false
                } else {
                    halfOpenInFlight = true
                    true
                }
            }
        }
    }

    fun recordSuccess() {
        state = State.CLOSED
        consecutiveFailures = 0
        halfOpenInFlight = false
    }

    fun recordFailure() {
        val now = clock.nowMillis()
        when (stateFor(now)) {
            State.HALF_OPEN -> open(now)
            else -> {
                consecutiveFailures++
                if (consecutiveFailures >= failureThreshold) open(now)
            }
        }
    }

    private fun open(now: Long) {
        state = State.OPEN
        openedAtMillis = now
        halfOpenInFlight = false
    }

    /** Resolves OPEN -> HALF_OPEN lazily based on elapsed time. */
    private fun stateFor(now: Long): State {
        if (state == State.OPEN && now - openedAtMillis >= openDurationMillis) {
            state = State.HALF_OPEN
            halfOpenInFlight = false
        }
        return state
    }
}
