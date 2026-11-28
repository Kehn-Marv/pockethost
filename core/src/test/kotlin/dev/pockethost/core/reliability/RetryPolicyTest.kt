package dev.pockethost.core.reliability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RetryPolicyTest {

    @Test
    fun `no retry policy never schedules a retry`() {
        assertNull(RetryPolicy.NO_RETRY.delayFor(1))
        assertEquals(false, RetryPolicy.NO_RETRY.hasAttemptsLeft(1))
    }

    @Test
    fun `exhausted attempts return null`() {
        val p = RetryPolicy(maxAttempts = 3)
        assertNotNull(p.delayFor(1))
        assertNotNull(p.delayFor(2))
        assertNull(p.delayFor(3))
    }

    @Test
    fun `no jitter grows exponentially and respects the cap`() {
        val p = RetryPolicy(
            maxAttempts = 10,
            baseDelayMillis = 1_000,
            maxDelayMillis = 8_000,
            multiplier = 2.0,
            jitter = RetryPolicy.Jitter.NONE,
        )
        assertEquals(1_000L, p.delayFor(1))
        assertEquals(2_000L, p.delayFor(2))
        assertEquals(4_000L, p.delayFor(3))
        assertEquals(8_000L, p.delayFor(4))
        assertEquals(8_000L, p.delayFor(5)) // capped
    }

    @Test
    fun `full jitter stays within zero and the capped ceiling`() {
        val p = RetryPolicy(
            maxAttempts = 50,
            baseDelayMillis = 1_000,
            maxDelayMillis = 60_000,
            multiplier = 2.0,
            jitter = RetryPolicy.Jitter.FULL,
        )
        val rnd = Random(42)
        repeat(1_000) {
            val attempt = rnd.nextInt(1, 10)
            val ceiling = minOf(1_000.0 * Math.pow(2.0, (attempt - 1).toDouble()), 60_000.0).toLong()
            val d = p.delayFor(attempt, rnd)!!
            assertTrue("delay $d must be >= 0", d >= 0)
            assertTrue("delay $d must be <= ceiling $ceiling", d <= ceiling)
        }
    }

    @Test
    fun `retry-after overrides the computed back-off`() {
        val p = RetryPolicy(
            baseDelayMillis = 1_000,
            jitter = RetryPolicy.Jitter.NONE,
        )
        val d = p.delayFor(1, retryAfterMillis = 30_000)
        assertEquals(30_000L, d)
    }

    @Test
    fun `huge attempt numbers do not overflow`() {
        val p = RetryPolicy(
            maxAttempts = Int.MAX_VALUE,
            baseDelayMillis = 1_000,
            maxDelayMillis = 120_000,
            multiplier = 3.0,
            jitter = RetryPolicy.Jitter.NONE,
        )
        assertEquals(120_000L, p.delayFor(1_000))
    }
}
