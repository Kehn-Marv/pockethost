package dev.pockethost.telegram

import dev.pockethost.core.reliability.FailureCategory
import dev.pockethost.core.reliability.JobProcessorLogic
import dev.pockethost.core.reliability.JobType
import dev.pockethost.core.reliability.RetryPolicy
import dev.pockethost.core.telegram.TelegramApi
import dev.pockethost.core.telegram.TelegramConnector
import dev.pockethost.core.telegram.TelegramDelivery
import dev.pockethost.core.telegram.TelegramKeys
import dev.pockethost.core.telegram.TelegramStateStore
import dev.pockethost.core.telegram.UpdateSink
import dev.pockethost.data.Store
import dev.pockethost.data.TelegramBot
import dev.pockethost.deploy.DeploymentManager
import dev.pockethost.jobs.Jobs
import dev.pockethost.network.ConnectivityMonitor
import dev.pockethost.observability.EventLog
import dev.pockethost.security.SecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.ConcurrentHashMap

/**
 * The Telegram integration: one long-polling [TelegramConnector] per *enabled bot of each project*
 * (a project may run several bots at once), with every update stored as a durable job before
 * Telegram is acknowledged.
 *
 * Flow: getUpdates -> durable `telegram.deliver` job (keyed by project+bot+update id, so a re-sent
 * update is never queued twice and two bots never collide on the same numeric id) -> POST to the
 * bot's local handler (tagged with `X-PocketHost-Bot`) -> optional reply as a separate
 * `telegram.reply` job (also keyed), sent with *that bot's* token. The tokens are held here only;
 * the workload never receives them, but it does learn each bot's id, username and delivery path
 * from `$POCKETHOST_TELEGRAM_BOTS` so it can route updates and replies.
 */
class TelegramManager(
    private val store: Store,
    private val secrets: SecretStore,
    private val deployments: DeploymentManager,
    private val jobs: Jobs,
    private val events: EventLog,
    private val connectivity: ConnectivityMonitor,
    private val scope: CoroutineScope,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val delivery = TelegramDelivery()
    /** Keyed by [statusKey] = "projectId/botId". */
    private val connectors = ConcurrentHashMap<String, TelegramConnector>()
    private val statusJobs = ConcurrentHashMap<String, Job>()
    /** True between [startAll] and [stopAll], i.e. while Hosting Mode is running. */
    @Volatile private var hostingActive = false
    private val _statuses = MutableStateFlow<Map<String, TelegramConnector.Status>>(emptyMap())
    /** Connector status keyed by [statusKey]. */
    val statuses: StateFlow<Map<String, TelegramConnector.Status>> = _statuses.asStateFlow()

    // botId defaults to "default" so any job queued under the pre-multi-bot schema (which carried
    // no bot id) still decodes and routes to the migrated default bot after an app update.
    @Serializable
    private data class DeliveryPayload(val updateId: Long, val update: String, val botId: String = SecretStore.DEFAULT_TELEGRAM_BOT)

    @Serializable
    private data class ReplyPayload(val method: String, val params: String, val botId: String = SecretStore.DEFAULT_TELEGRAM_BOT)

    private val generation: StateFlow<Long> = connectivity.state.map { it.generation }
        .stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, connectivity.state.value.generation)

    private val stateStore = object : TelegramStateStore {
        override fun offset(projectId: String, botId: String): Long =
            store.telegramBot(projectId, botId)?.offset ?: 0

        override fun markProcessed(projectId: String, botId: String, updateId: Long, newOffset: Long): Boolean =
            store.markTelegramUpdate(projectId, botId, updateId, newOffset, System.currentTimeMillis())

        override fun saveStatus(projectId: String, botId: String, status: TelegramConnector.Status) {
            _statuses.update { it + (statusKey(projectId, botId) to status) }
            store.telegramBot(projectId, botId)?.let {
                if (it.status != status.phase.name || it.statusDetail != status.detail) {
                    store.upsertTelegramBot(it.copy(status = status.phase.name, statusDetail = status.detail, updatedAt = System.currentTimeMillis()))
                }
            }
        }
    }

    private val sink = UpdateSink { projectId, botId, updateId, update ->
        // Idempotency key = project+bot+update id, so a re-sent update cannot create a second
        // delivery and two bots cannot collide on the same numeric update id.
        jobs.engine.submit(
            projectId = projectId,
            type = TYPE_DELIVER,
            payload = json.encodeToString(DeliveryPayload.serializer(), DeliveryPayload(updateId, update.toString(), botId)),
            idempotencyKey = TelegramKeys.delivery(projectId, botId, updateId),
            idempotent = true, // handlers are told deliveries are at-least-once
        )
        true
    }

    /** Registers the two job types. Call before the job engine starts. */
    fun registerJobs() {
        jobs.register(
            JobType(
                name = TYPE_DELIVER,
                retry = RetryPolicy(maxAttempts = 12, baseDelayMillis = 2_000, maxDelayMillis = 5 * 60_000),
                timeoutMillis = 45_000,
                handler = { job, payload ->
                    val p = json.decodeFromString(DeliveryPayload.serializer(), payload ?: return@JobType permanent("missing payload"))
                    val bot = store.telegramBot(job.projectId, p.botId) ?: return@JobType permanent("Telegram bot is no longer configured")
                    val port = deliveryPort(job.projectId) ?: return@JobType JobProcessorLogic.Outcome.Failure(FailureCategory.TRANSIENT, "project has no HTTP port yet")
                    val r = delivery.deliver(port, bot.deliveryPath, p.botId, p.updateId, p.update)
                    if (r.outcome == JobProcessorLogic.Outcome.Success && r.replyMethod != null) {
                        jobs.engine.submit(
                            projectId = job.projectId,
                            type = TYPE_REPLY,
                            payload = json.encodeToString(ReplyPayload.serializer(), ReplyPayload(r.replyMethod!!, r.replyParams.toString(), p.botId)),
                            idempotencyKey = TelegramKeys.reply(job.projectId, p.botId, p.updateId),
                            idempotent = false,
                        )
                    }
                    r.outcome
                },
            ),
        )
        jobs.register(
            JobType(
                name = TYPE_REPLY,
                retry = RetryPolicy(maxAttempts = 6, baseDelayMillis = 1_000, maxDelayMillis = 60_000),
                timeoutMillis = 30_000,
                needsNetwork = true,
                handler = { job, payload ->
                    val p = json.decodeFromString(ReplyPayload.serializer(), payload ?: return@JobType permanent("missing payload"))
                    val token = secrets.revealOne(job.projectId, SecretStore.telegramTokenName(p.botId)) ?: return@JobType permanent("bot token was removed")
                    delivery.reply(TelegramApi(token), p.method, json.parseToJsonElement(p.params).jsonObject)
                },
            ),
        )
    }

    private fun permanent(msg: String) = JobProcessorLogic.Outcome.Failure(FailureCategory.PERMANENT, msg)

    /** The loopback port of the project's active deployment (its first declared port). */
    private fun deliveryPort(projectId: String): Int? {
        val p = store.project(projectId) ?: return null
        val dep = p.activeDeploymentId?.let { deployments.get(it) } ?: return null
        return deployments.manifestOf(dep)?.ports?.firstOrNull()?.port
    }

    /** All configured bots of a project (for the UI). */
    fun bots(projectId: String): List<TelegramBot> = store.telegramBots(projectId)

    /**
     * Adds (or, if the same bot is re-added, re-tokens) a bot. Validates the token with getMe,
     * derives a stable bot id from its username, stores the token under that bot's reserved secret
     * name, and enables it. Returns the bot's username.
     */
    suspend fun addBot(projectId: String, token: String): String {
        require(TOKEN_SHAPE.matches(token.trim())) { "That does not look like a bot token (expected 123456:ABC…)" }
        val me = TelegramApi(token.trim()).getMe()
        val username = (me["username"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "bot"
        val botId = sanitizeBotId(username)
        val now = System.currentTimeMillis()
        secrets.put(projectId, SecretStore.telegramTokenName(botId), token.trim())
        val existing = store.telegramBot(projectId, botId)
        val bot = (existing ?: TelegramBot(
            projectId = projectId, botId = botId, username = username, enabled = true,
            deliveryPath = DEFAULT_DELIVERY_PATH, offset = 0, status = "DISABLED", statusDetail = null, updatedAt = now,
        )).copy(username = username, updatedAt = now)
        store.upsertTelegramBot(bot)
        events.info(projectId, "telegram_token", "Telegram bot @$username connected")
        if (bot.enabled && hostingActive) start(projectId, botId)
        return username
    }

    fun setBotEnabled(projectId: String, botId: String, enabled: Boolean) {
        val bot = store.telegramBot(projectId, botId) ?: return
        store.upsertTelegramBot(bot.copy(enabled = enabled, updatedAt = System.currentTimeMillis()))
        if (enabled && hostingActive) start(projectId, botId) else if (!enabled) stop(projectId, botId)
    }

    fun removeBot(projectId: String, botId: String) {
        stop(projectId, botId)
        runCatching { secrets.delete(projectId, SecretStore.telegramTokenName(botId)) }
        store.deleteTelegramBot(projectId, botId)
        _statuses.update { it - statusKey(projectId, botId) }
    }

    fun start(projectId: String, botId: String) {
        if (!hostingActive) return
        val bot = store.telegramBot(projectId, botId) ?: return
        if (!bot.enabled) return
        val token = secrets.revealOne(projectId, SecretStore.telegramTokenName(botId)) ?: return
        val key = statusKey(projectId, botId)
        if (connectors[key]?.isRunning == true) return
        val c = TelegramConnector(
            projectId = projectId,
            botId = botId,
            api = TelegramApi(token),
            store = stateStore,
            sink = sink,
            scope = scope,
            networkGeneration = generation,
            isOnline = { connectivity.state.value.isOnline },
        )
        connectors[key] = c
        statusJobs.remove(key)?.cancel()
        statusJobs[key] = scope.launch { c.status.collect { stateStore.saveStatus(projectId, botId, it) } }
        c.start()
    }

    fun stop(projectId: String, botId: String) {
        val key = statusKey(projectId, botId)
        connectors.remove(key)?.stop()
        statusJobs.remove(key)?.cancel()
        _statuses.update { it + (key to TelegramConnector.Status(TelegramConnector.Phase.STOPPED)) }
    }

    /** Called when Hosting Mode starts. */
    fun startAll() {
        hostingActive = true
        store.allTelegramBots().filter { it.enabled }.forEach { start(it.projectId, it.botId) }
    }

    /** Called when Hosting Mode stops. */
    fun stopAll() {
        hostingActive = false
        val keys = connectors.keys.toList()
        keys.forEach { key ->
            connectors.remove(key)?.stop()
            statusJobs.remove(key)?.cancel()
        }
        _statuses.update { m -> m + keys.associateWith { TelegramConnector.Status(TelegramConnector.Phase.STOPPED) } }
    }

    fun pruneProcessed() = runCatching { store.pruneTelegramProcessed(System.currentTimeMillis() - 3L * 24 * 60 * 60 * 1000) }

    private fun sanitizeBotId(username: String): String {
        val s = username.lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it == '_' }.take(32)
        return s.ifBlank { "bot" }
    }

    companion object {
        const val TYPE_DELIVER = "telegram.deliver"
        const val TYPE_REPLY = "telegram.reply"

        /**
         * Default path on the workload where updates are POSTed. All of a project's bots share it;
         * the workload tells them apart with the `X-PocketHost-Bot` header. Keeping one path makes a
         * single-bot workload trivial and keeps the long-standing `/telegram` handler working.
         */
        const val DEFAULT_DELIVERY_PATH = "/telegram"

        /** Map/status key for one bot of a project. */
        fun statusKey(projectId: String, botId: String) = "$projectId/$botId"

        private val TOKEN_SHAPE = Regex("^\\d{5,16}:[A-Za-z0-9_-]{30,64}$")
    }
}
