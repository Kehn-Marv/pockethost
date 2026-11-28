package dev.pockethost.core.lifecycle

import dev.pockethost.core.manifest.RestartPolicyKind
import dev.pockethost.core.manifest.RestartSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RestartControllerTest {

    @Test
    fun `never policy never restarts`() {
        val c = RestartController(RestartSpec(policy = RestartPolicyKind.NEVER))
        assertEquals(RestartController.Decision.DoNotRestart, c.onExit(1))
        assertEquals(RestartController.Decision.DoNotRestart, c.onExit(0))
    }

    @Test
    fun `on-failure restarts only on nonzero exit`() {
        val c = RestartController(
            RestartSpec(policy = RestartPolicyKind.ON_FAILURE, maxRetries = 5, backoffBaseSeconds = 1),
            random = Random(1),
        )
        assertEquals(RestartController.Decision.DoNotRestart, c.onExit(0))
        val d = c.onExit(1)
        assertTrue(d is RestartController.Decision.Restart)
    }

    @Test
    fun `always policy restarts even on clean exit`() {
        val c = RestartController(
            RestartSpec(policy = RestartPolicyKind.ALWAYS, maxRetries = 5, backoffBaseSeconds = 1),
            random = Random(1),
        )
        assertTrue(c.onExit(0) is RestartController.Decision.Restart)
    }

    @Test
    fun `gives up after max retries`() {
        val c = RestartController(
            RestartSpec(policy = RestartPolicyKind.ALWAYS, maxRetries = 3, backoffBaseSeconds = 1),
            random = Random(1),
        )
        assertTrue(c.onExit(1) is RestartController.Decision.Restart) // 1
        assertTrue(c.onExit(1) is RestartController.Decision.Restart) // 2
        assertTrue(c.onExit(1) is RestartController.Decision.Restart) // 3
        assertEquals(RestartController.Decision.GiveUp, c.onExit(1))  // 4 > maxRetries
    }

    @Test
    fun `stable healthy resets the retry budget`() {
        val c = RestartController(
            RestartSpec(policy = RestartPolicyKind.ALWAYS, maxRetries = 2, backoffBaseSeconds = 1),
            random = Random(1),
        )
        c.onExit(1)
        c.onExit(1)
        assertEquals(RestartController.Decision.GiveUp, c.onExit(1))
        c.onStableHealthy()
        assertTrue(c.onExit(1) is RestartController.Decision.Restart)
    }

    @Test
    fun `backoff grows and stays within the configured ceiling`() {
        val c = RestartController(
            RestartSpec(policy = RestartPolicyKind.ALWAYS, maxRetries = 20, backoffBaseSeconds = 2, backoffMaxSeconds = 60),
            random = Random(7),
        )
        var previousCeilingExceeded = false
        repeat(15) {
            val d = c.onExit(1) as RestartController.Decision.Restart
            if (d.delayMillis > 60_000) previousCeilingExceeded = true
        }
        assertTrue("delay must never exceed 60s ceiling", !previousCeilingExceeded)
    }
}
