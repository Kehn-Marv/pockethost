package dev.pockethost.core.gateway

import dev.pockethost.core.util.Clock
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Decides whether a request may reach a service. Tokens are compared in constant time.
 *
 * Accepted credentials, in order:
 * 1. `X-PocketHost-Token: <token>` (for API clients; leaves `Authorization` for the app itself)
 * 2. `Authorization: Bearer <token>`
 * 3. `Authorization: Basic base64(any-user:<token>)` (so a browser can log in with a prompt)
 */
class TokenAuthenticator(token: String?) {

    @Volatile private var token: String? = token

    /**
     * Replaces the accepted token. Takes effect for the next request on every listener and tunnel
     * stream that shares this authenticator, so a rotated token stops working immediately.
     */
    fun replace(newToken: String?) {
        token = newToken
    }

    /** True when no credential is required (a null token). PocketHost itself always sets a token. */
    val isOpen: Boolean get() = token == null

    sealed interface Result {
        /** Authenticated. [consumedHeader] is removed before forwarding so the token never reaches the app. */
        data class Allowed(val consumedHeader: String?) : Result
        data object Missing : Result
        data object Invalid : Result
    }

    fun check(head: HttpHead): Result {
        val expected = token ?: return Result.Allowed(null)
        head.header("X-PocketHost-Token")?.let { return if (equal(it, expected)) Result.Allowed("X-PocketHost-Token") else Result.Invalid }
        val auth = head.header("Authorization") ?: return Result.Missing
        val presented = when {
            auth.startsWith("Bearer ", ignoreCase = true) -> auth.substring(7).trim()
            auth.startsWith("Basic ", ignoreCase = true) -> runCatching {
                String(Base64.getDecoder().decode(auth.substring(6).trim()), Charsets.UTF_8).substringAfter(':', "")
            }.getOrDefault("")
            else -> return Result.Invalid
        }
        return if (equal(presented, expected)) Result.Allowed("Authorization") else Result.Invalid
    }

    private fun equal(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}

/**
 * Per-client token-bucket rate limiting plus lockout after repeated authentication failures.
 * Both are keyed by client address and bounded in memory.
 */
class ClientGuard(
    private val clock: Clock = Clock.System,
    private val requestsPerSecond: Double = 20.0,
    private val burst: Double = 40.0,
    private val maxAuthFailures: Int = 10,
    private val failureWindowMillis: Long = 60_000,
    private val lockoutMillis: Long = 5 * 60_000,
    private val maxTrackedClients: Int = 4_096,
) {
    private class Bucket(var tokens: Double, var updatedAt: Long)
    private class Failures(var count: Int, var windowStart: Long, var lockedUntil: Long = 0)

    private val buckets = ConcurrentHashMap<String, Bucket>()
    private val failures = ConcurrentHashMap<String, Failures>()

    enum class Verdict { ALLOW, RATE_LIMITED, LOCKED_OUT }

    fun admit(client: String): Verdict {
        val now = clock.nowMillis()
        failures[client]?.let { if (it.lockedUntil > now) return Verdict.LOCKED_OUT }
        if (buckets.size > maxTrackedClients) buckets.clear() // crude bound against address floods
        val b = buckets.computeIfAbsent(client) { Bucket(burst, now) }
        synchronized(b) {
            val elapsed = (now - b.updatedAt).coerceAtLeast(0) / 1000.0
            b.tokens = minOf(burst, b.tokens + elapsed * requestsPerSecond)
            b.updatedAt = now
            if (b.tokens < 1.0) return Verdict.RATE_LIMITED
            b.tokens -= 1.0
        }
        return Verdict.ALLOW
    }

    fun recordAuthFailure(client: String) {
        val now = clock.nowMillis()
        if (failures.size > maxTrackedClients) failures.clear()
        val f = failures.computeIfAbsent(client) { Failures(0, now) }
        synchronized(f) {
            if (now - f.windowStart > failureWindowMillis) {
                f.count = 0
                f.windowStart = now
            }
            f.count++
            if (f.count >= maxAuthFailures) f.lockedUntil = now + lockoutMillis
        }
    }

    fun recordAuthSuccess(client: String) {
        failures.remove(client)
    }
}

/** Traffic counters for one service. */
class TrafficStats {
    @Volatile var requests = 0L; private set
    @Volatile var rejected = 0L; private set
    @Volatile var bytesIn = 0L; private set
    @Volatile var bytesOut = 0L; private set

    @Synchronized fun request() { requests++ }
    @Synchronized fun reject() { rejected++ }
    @Synchronized fun addIn(n: Long) { bytesIn += n }
    @Synchronized fun addOut(n: Long) { bytesOut += n }
}
