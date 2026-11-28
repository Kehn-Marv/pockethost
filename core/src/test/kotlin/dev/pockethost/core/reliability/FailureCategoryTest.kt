package dev.pockethost.core.reliability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FailureCategoryTest {

    @Test
    fun `http status mapping`() {
        assertEquals(FailureCategory.TRANSIENT, FailureCategory.fromHttpStatus(408))
        assertEquals(FailureCategory.RATE_LIMITED, FailureCategory.fromHttpStatus(429))
        assertEquals(FailureCategory.RATE_LIMITED, FailureCategory.fromHttpStatus(503))
        assertEquals(FailureCategory.AUTH, FailureCategory.fromHttpStatus(401))
        assertEquals(FailureCategory.AUTH, FailureCategory.fromHttpStatus(403))
        assertEquals(FailureCategory.PERMANENT, FailureCategory.fromHttpStatus(400))
        assertEquals(FailureCategory.PERMANENT, FailureCategory.fromHttpStatus(404))
        assertEquals(FailureCategory.TRANSIENT, FailureCategory.fromHttpStatus(500))
        assertEquals(FailureCategory.TRANSIENT, FailureCategory.fromHttpStatus(502))
    }

    @Test
    fun `retryable flags`() {
        assertTrue(FailureCategory.TRANSIENT.isRetryable)
        assertTrue(FailureCategory.RATE_LIMITED.isRetryable)
        assertFalse(FailureCategory.PERMANENT.isRetryable)
        assertFalse(FailureCategory.AUTH.isRetryable)
        assertFalse(FailureCategory.INDETERMINATE.isRetryable)
    }

    @Test
    fun `transport failure is transient only before any response bytes`() {
        assertEquals(FailureCategory.TRANSIENT, FailureCategory.fromTransport(responseStarted = false))
        assertEquals(FailureCategory.INDETERMINATE, FailureCategory.fromTransport(responseStarted = true))
    }

    @Test(expected = IllegalStateException::class)
    fun `success status is not a failure`() {
        FailureCategory.fromHttpStatus(200)
    }
}
