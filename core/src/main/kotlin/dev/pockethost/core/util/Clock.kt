package dev.pockethost.core.util

/**
 * Abstraction over the wall clock so time-dependent logic (retries, back-off, leases, circuit
 * breakers) can be tested deterministically.
 */
fun interface Clock {
    /** Milliseconds since the Unix epoch. */
    fun nowMillis(): Long

    companion object {
        /** The real system clock. */
        val System: Clock = Clock { java.lang.System.currentTimeMillis() }
    }
}

/** A controllable clock for tests. Not thread-safe; drive it from a single test thread. */
class MutableClock(private var now: Long = 0L) : Clock {
    override fun nowMillis(): Long = now

    fun advanceBy(millis: Long) {
        require(millis >= 0) { "cannot move time backwards" }
        now += millis
    }

    fun set(millis: Long) {
        now = millis
    }
}
