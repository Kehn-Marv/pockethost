package dev.pockethost.core.reliability

import kotlin.math.min
import kotlin.random.Random

/**
 * How failed work is retried.
 *
 * Delays grow exponentially and are then randomised with full jitter to avoid thundering-herd
 * retries after a shared outage (for example every workload reconnecting the instant Wi-Fi
 * returns). A server-provided `Retry-After` always wins over the computed back-off.
 *
 * @param maxAttempts total attempts including the first. 1 means "never retry".
 * @param baseDelayMillis delay used for the first retry before jitter.
 * @param maxDelayMillis ceiling for the exponential component.
 * @param multiplier growth factor per attempt.
 * @param jitter jitter strategy applied to the computed delay.
 */
data class RetryPolicy(
    val maxAttempts: Int = 5,
    val baseDelayMillis: Long = 1_000,
    val maxDelayMillis: Long = 5 * 60_000,
    val multiplier: Double = 2.0,
    val jitter: Jitter = Jitter.FULL,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
        require(baseDelayMillis >= 0) { "baseDelayMillis must be >= 0" }
        require(maxDelayMillis >= baseDelayMillis) { "maxDelayMillis must be >= baseDelayMillis" }
        require(multiplier >= 1.0) { "multiplier must be >= 1.0" }
    }

    enum class Jitter { NONE, FULL, EQUAL }

    /**
     * The delay before the retry that follows [attemptNumber] (1-based: the delay after the first
     * failed attempt is `delayFor(1)`). Returns null when no further attempt is allowed.
     *
     * @param retryAfterMillis an optional server-specified minimum wait that takes precedence.
     */
    fun delayFor(
        attemptNumber: Int,
        random: Random = Random.Default,
        retryAfterMillis: Long? = null,
    ): Long? {
        require(attemptNumber >= 1) { "attemptNumber is 1-based" }
        if (attemptNumber >= maxAttempts) return null

        // Exponential component, overflow-safe.
        val exp = baseDelayMillis.toDouble() * pow(multiplier, attemptNumber - 1)
        val capped = min(exp, maxDelayMillis.toDouble()).toLong().coerceAtLeast(0)

        val jittered = when (jitter) {
            Jitter.NONE -> capped
            Jitter.FULL -> if (capped <= 0) 0 else random.nextLong(capped + 1)
            Jitter.EQUAL -> {
                val half = capped / 2
                half + if (half <= 0) 0 else random.nextLong(half + 1)
            }
        }

        val floor = retryAfterMillis ?: 0L
        return maxOf(jittered, floor)
    }

    /** True if another attempt is permitted after [attemptNumber] failed attempts. */
    fun hasAttemptsLeft(attemptNumber: Int): Boolean = attemptNumber < maxAttempts

    private fun pow(base: Double, exp: Int): Double {
        var result = 1.0
        repeat(exp) {
            result *= base
            if (result.isInfinite()) return Double.MAX_VALUE
        }
        return result
    }

    companion object {
        /** A conservative default suitable for network calls. */
        val DEFAULT = RetryPolicy()

        /** For operations that must not be retried automatically. */
        val NO_RETRY = RetryPolicy(maxAttempts = 1)
    }
}
