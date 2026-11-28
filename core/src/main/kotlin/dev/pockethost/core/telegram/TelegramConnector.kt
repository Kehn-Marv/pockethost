package dev.pockethost.core.telegram

import dev.pockethost.core.reliability.FailureCategory
import dev.pockethost.core.reliability.RetryPolicy
import dev.pockethost.core.util.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.random.Random

/**
 * Durable connector state. Implemented over the encrypted database on device.
 *
 * Every method is scoped to one bot, identified by `(projectId, botId)`. A project may run several
 * bots at once, and each bot has its own independent update-id sequence and offset, so the bot id
 * must be part of the key or two bots could collide on the same numeric update id.
 */
interface TelegramStateStore {
    fun offset(projectId: String, botId: String): Long

    /**
     * Records [updateId] as processed for this bot and advances its stored offset to [newOffset],
     * atomically. Returns false if this update was already recorded (a duplicate delivery).
     */
    fun markProcessed(projectId: String, botId: String, updateId: Long, newOffset: Long): Boolean

    fun saveStatus(projectId: String, botId: String, status: TelegramConnector.Status)
}

/**
 * Receives each new update exactly once from the connector's point of view. Must persist it (for
 * example as a durable job keyed by `(projectId, botId, updateId)`) before returning true.
 */
fun interface UpdateSink {
    fun accept(projectId: String, botId: String, updateId: Long, update: JsonObject): Boolean
}

/**
 * Long-polls the Telegram Bot API on behalf of one project.
 *
 * Delivery guarantee: Telegram re-sends any update until a later `getUpdates` call passes an offset
 * above it. The connector hands each update to the durable [UpdateSink] and records its id *before*
 * advancing the offset, so a crash at any point either re-fetches an update (and the processed-id
 * record suppresses the duplicate) or has already persisted it. Updates are neither lost nor
 * processed twice.
 *
 * Resilience: transient failures (DNS, timeouts, resets, TLS errors, 5xx) back off with full jitter
 * up to [maxBackoffMillis], and a change of the device's default network cuts the wait short so the
 * bot reconnects as soon as Wi-Fi or mobile data returns. 401 stops polling until the token is
 * fixed; 409 means another poller or a webhook owns the bot.
 */
class TelegramConnector(
    val projectId: String,
    /** Which bot of the project this connector polls. A project may run several. */
    val botId: String,
    private val api: TelegramApi,
    private val store: TelegramStateStore,
    private val sink: UpdateSink,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    private val random: Random = Random.Default,
    private val pollTimeoutSeconds: Int = 50,
    private val baseBackoffMillis: Long = 1_000,
    private val maxBackoffMillis: Long = 60_000,
    private val conflictBackoffMillis: Long = 30_000,
    /** Emits whenever the default network changes; used to retry immediately on reconnect. */
    private val networkGeneration: StateFlow<Long>? = null,
    private val isOnline: () -> Boolean = { true },
) {
    enum class Phase { STOPPED, CONNECTING, ONLINE, RECONNECTING, OFFLINE, AUTH_FAILED, CONFLICT }

    data class Status(
        val phase: Phase,
        val detail: String? = null,
        val lastSuccessAt: Long? = null,
        val consecutiveFailures: Int = 0,
        val nextAttemptAt: Long? = null,
        val delivered: Long = 0,
        val duplicatesSuppressed: Long = 0,
    )

    private val _status = MutableStateFlow(Status(Phase.STOPPED))
    val status: StateFlow<Status> = _status.asStateFlow()

    @Volatile private var job: Job? = null

    val isRunning: Boolean get() = job?.isActive == true

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch { loop() }
    }

    fun stop() {
        job?.cancel()
        job = null
        update(_status.value.copy(phase = Phase.STOPPED, detail = null, nextAttemptAt = null))
    }

    private suspend fun loop() {
        val backoff = RetryPolicy(
            maxAttempts = Int.MAX_VALUE,
            baseDelayMillis = baseBackoffMillis,
            maxDelayMillis = maxBackoffMillis,
            jitter = RetryPolicy.Jitter.FULL,
        )
        var failures = 0
        update(_status.value.copy(phase = Phase.CONNECTING, detail = null))
        while (scope.isActive) {
            // Captured before the attempt, so a network change that happens while the request is
            // failing (or just after) still cuts the following back-off short.
            val genAtAttempt = networkGeneration?.value
            if (!isOnline()) {
                update(_status.value.copy(phase = Phase.OFFLINE, detail = "Waiting for a network connection", nextAttemptAt = null))
                waitForNetworkChange(Long.MAX_VALUE, genAtAttempt)
                continue
            }
            try {
                val offset = store.offset(projectId, botId)
                val updates = api.getUpdates(offset, pollTimeoutSeconds)
                failures = 0
                var delivered = _status.value.delivered
                var dupes = _status.value.duplicatesSuppressed
                for (u in updates) {
                    val id = u["update_id"]?.jsonPrimitive?.longOrNull ?: continue
                    // Persist first, then advance the offset. Order matters for crash safety.
                    sink.accept(projectId, botId, id, u)
                    if (store.markProcessed(projectId, botId, id, newOffset = id + 1)) delivered++ else dupes++
                }
                update(Status(Phase.ONLINE, detail = null, lastSuccessAt = clock.nowMillis(), delivered = delivered, duplicatesSuppressed = dupes))
            } catch (e: CancellationException) {
                throw e
            } catch (e: TelegramException) {
                when {
                    e.httpStatus == 401 || e.category == FailureCategory.AUTH -> {
                        update(_status.value.copy(phase = Phase.AUTH_FAILED, detail = "Telegram rejected the bot token. Update it to resume.", nextAttemptAt = null))
                        return // nothing will fix this except a new token
                    }
                    e.httpStatus == 409 -> {
                        failures++
                        val at = clock.nowMillis() + conflictBackoffMillis
                        update(_status.value.copy(phase = Phase.CONFLICT, detail = "Another instance is polling this bot, or a webhook is set", consecutiveFailures = failures, nextAttemptAt = at))
                        delay(conflictBackoffMillis)
                    }
                    e.category == FailureCategory.RATE_LIMITED -> {
                        val waitMs = (e.retryAfterSeconds ?: 5) * 1000L
                        update(_status.value.copy(phase = Phase.RECONNECTING, detail = "Rate limited by Telegram; waiting ${waitMs / 1000}s", nextAttemptAt = clock.nowMillis() + waitMs))
                        delay(waitMs)
                    }
                    else -> {
                        failures++
                        val waitMs = backoff.delayFor(failures.coerceAtMost(30), random) ?: maxBackoffMillis
                        update(_status.value.copy(phase = Phase.RECONNECTING, detail = e.message, consecutiveFailures = failures, nextAttemptAt = clock.nowMillis() + waitMs))
                        waitForNetworkChange(waitMs, genAtAttempt)
                    }
                }
            } catch (e: Exception) {
                failures++
                val waitMs = backoff.delayFor(failures.coerceAtMost(30), random) ?: maxBackoffMillis
                update(_status.value.copy(phase = Phase.RECONNECTING, detail = api.redact("${e::class.simpleName}: ${e.message}"), consecutiveFailures = failures, nextAttemptAt = clock.nowMillis() + waitMs))
                waitForNetworkChange(waitMs, genAtAttempt)
            }
        }
    }

    /**
     * Sleeps up to [maxMillis], returning early once the default network differs from [since] (the
     * generation observed when the failed attempt began). Returns immediately if it already changed.
     */
    private suspend fun waitForNetworkChange(maxMillis: Long, since: Long?) {
        val gen = networkGeneration
        if (gen == null || since == null) {
            delay(maxMillis.coerceAtMost(maxBackoffMillis))
            return
        }
        withTimeoutOrNull(maxMillis.coerceAtMost(maxBackoffMillis)) { gen.first { it != since } }
    }

    private fun update(s: Status) {
        _status.value = s
        runCatching { store.saveStatus(projectId, botId, s) }
    }
}

/**
 * Builds the durable idempotency keys for an update. The bot id is part of the key because each bot
 * has an independent update-id sequence, so without it two bots in one project could collide on the
 * same numeric id and one update would be silently suppressed as a "duplicate".
 */
object TelegramKeys {
    fun delivery(projectId: String, botId: String, updateId: Long) = "tg:$projectId:$botId:$updateId"
    fun reply(projectId: String, botId: String, updateId: Long) = "tg-reply:$projectId:$botId:$updateId"
}
