package dev.pockethost.core.lifecycle

import dev.pockethost.core.manifest.RestartPolicyKind
import dev.pockethost.core.manifest.RestartSpec
import dev.pockethost.core.reliability.RetryPolicy
import kotlin.random.Random

/**
 * Decides whether and when a crashed or exited workload should be restarted.
 *
 * This holds the per-workload attempt counter and converts the manifest's [RestartSpec] into a
 * concrete back-off using the same jittered exponential strategy as the job queue. It is pure and
 * stateful-but-deterministic (the caller supplies `now` and a [Random]) so the supervisor's restart
 * behaviour can be tested without real processes or timers.
 */
class RestartController(
    spec: RestartSpec,
    private val random: Random = Random.Default,
) {
    private val policy = spec.policy
    private val retry = RetryPolicy(
        maxAttempts = spec.maxRetries + 1, // +1 because the first run is not a "retry"
        baseDelayMillis = spec.backoffBaseSeconds * 1_000L,
        maxDelayMillis = spec.backoffMaxSeconds * 1_000L,
        multiplier = 2.0,
        jitter = RetryPolicy.Jitter.EQUAL,
    )

    private var attempts = 0

    sealed interface Decision {
        /** Restart after [delayMillis]; this is attempt number [attempt]. */
        data class Restart(val delayMillis: Long, val attempt: Int) : Decision

        /** The policy says not to restart for this exit (clean exit under on-failure, or never). */
        data object DoNotRestart : Decision

        /** Restarts are warranted but the retry budget is exhausted. */
        data object GiveUp : Decision
    }

    /**
     * Report that the process exited with [exitCode]. Returns the restart decision.
     */
    fun onExit(exitCode: Int): Decision {
        val shouldConsiderRestart = when (policy) {
            RestartPolicyKind.NEVER -> false
            RestartPolicyKind.ON_FAILURE -> exitCode != 0
            RestartPolicyKind.ALWAYS -> true
        }
        if (!shouldConsiderRestart) {
            attempts = 0
            return Decision.DoNotRestart
        }

        attempts += 1
        val delay = retry.delayFor(attempts, random)
            ?: return Decision.GiveUp
        return Decision.Restart(delayMillis = delay, attempt = attempts)
    }

    /**
     * Called once the workload has been healthy long enough to be considered stable, which resets
     * the attempt counter so an occasional later crash still gets the full retry budget.
     */
    fun onStableHealthy() {
        attempts = 0
    }

    fun reset() {
        attempts = 0
    }

    fun attemptsUsed(): Int = attempts
}
