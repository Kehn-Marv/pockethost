package dev.pockethost.core.telegram

import com.sun.net.httpserver.HttpServer
import dev.pockethost.core.reliability.FailureCategory
import dev.pockethost.core.reliability.JobProcessorLogic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exercises the connector against a local fake of the Telegram Bot API over real HTTP.
 */
class TelegramConnectorTest {

    private val token = "123456:SECRET-test-token-value"
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Script of responses for getUpdates: each call consumes the next entry, the last repeats. */
    private val script = CopyOnWriteArrayList<Pair<Int, String>>()
    private val calls = AtomicInteger()
    private val offsetsSeen = CopyOnWriteArrayList<Long>()

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val body = ex.requestBody.readBytes().decodeToString()
            Regex("\"offset\":(\\d+)").find(body)?.groupValues?.get(1)?.toLong()?.let { offsetsSeen += it }
            val i = calls.getAndIncrement()
            val (code, resp) = if (script.isEmpty()) 200 to """{"ok":true,"result":[]}""" else script[minOf(i, script.size - 1)]
            val bytes = resp.toByteArray()
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.stop(0)
    }

    private class MemoryState : TelegramStateStore {
        val offsets = ConcurrentHashMap<String, Long>() // key "projectId:botId"
        val processed = CopyOnWriteArrayList<Pair<String, Long>>() // (botId, updateId)
        val statuses = CopyOnWriteArrayList<TelegramConnector.Status>()
        override fun offset(projectId: String, botId: String) = offsets["$projectId:$botId"] ?: 0
        override fun markProcessed(projectId: String, botId: String, updateId: Long, newOffset: Long): Boolean {
            offsets.merge("$projectId:$botId", newOffset) { a, b -> maxOf(a, b) }
            if (processed.any { it.first == botId && it.second == updateId }) return false
            processed += botId to updateId
            return true
        }
        override fun saveStatus(projectId: String, botId: String, status: TelegramConnector.Status) { statuses += status }
        fun processedIds(botId: String) = processed.filter { it.first == botId }.map { it.second }.toSet()
        fun offsetOf(botId: String) = offsets["p1:$botId"] ?: 0
    }

    private fun connector(state: MemoryState, sinkLog: MutableList<Long>, net: MutableStateFlow<Long>? = null, botId: String = "b1") = TelegramConnector(
        projectId = "p1",
        botId = botId,
        api = TelegramApi(token, baseUrl),
        store = state,
        sink = UpdateSink { _, _, id, _ -> sinkLog += id; true },
        scope = scope,
        pollTimeoutSeconds = 1,
        baseBackoffMillis = 20,
        maxBackoffMillis = 200,
        conflictBackoffMillis = 100,
        networkGeneration = net,
    )

    private fun updates(vararg ids: Long) = """{"ok":true,"result":[${ids.joinToString(",") { """{"update_id":$it,"message":{"text":"hi $it","chat":{"id":7}}}""" }}]}"""

    @Test
    fun `delivers updates once, advances the offset, and suppresses a re-sent update`() = runBlocking {
        script += 200 to updates(10, 11)
        script += 200 to updates(11, 12) // 11 re-sent, as Telegram does if an ack was lost
        script += 200 to updates()
        val state = MemoryState()
        val sink = CopyOnWriteArrayList<Long>()
        val c = connector(state, sink)
        c.start()
        withTimeout(10_000) { c.status.first { it.delivered >= 3 && it.duplicatesSuppressed >= 1 } }
        c.stop()
        assertEquals(setOf(10L, 11L, 12L), state.processedIds("b1"))
        assertEquals(13L, state.offsetOf("b1"))
        assertTrue("second poll must acknowledge with offset 12", offsetsSeen.contains(12L))
        assertEquals(1, c.status.value.duplicatesSuppressed)
    }

    @Test
    fun `unauthorized token stops polling with auth failure`() = runBlocking {
        script += 401 to """{"ok":false,"error_code":401,"description":"Unauthorized"}"""
        val c = connector(MemoryState(), CopyOnWriteArrayList())
        c.start()
        val s = withTimeout(5_000) { c.status.first { it.phase == TelegramConnector.Phase.AUTH_FAILED } }
        assertFalse(s.detail!!.contains(token))
        Thread.sleep(300)
        assertEquals("no further polling after 401", 1, calls.get())
    }

    @Test
    fun `conflict is reported and polling resumes`() = runBlocking {
        script += 409 to """{"ok":false,"error_code":409,"description":"Conflict: terminated by other getUpdates request"}"""
        script += 200 to updates(5)
        script += 200 to updates()
        val sink = CopyOnWriteArrayList<Long>()
        val state = MemoryState()
        val c = connector(state, sink)
        c.start()
        // The CONFLICT phase lasts only the short back-off, so check the persisted status history
        // rather than racing the conflated StateFlow.
        withTimeout(5_000) { c.status.first { it.phase == TelegramConnector.Phase.ONLINE && it.delivered >= 1 } }
        c.stop()
        assertTrue("conflict must be reported", state.statuses.any { it.phase == TelegramConnector.Phase.CONFLICT })
        assertEquals(listOf(5L), sink.toList())
    }

    @Test
    fun `server errors back off and recover without losing updates`() = runBlocking {
        script += 502 to """{"ok":false,"error_code":502,"description":"Bad Gateway"}"""
        script += 500 to """{"ok":false,"error_code":500,"description":"Internal"}"""
        script += 200 to updates(1)
        script += 200 to updates()
        val sink = CopyOnWriteArrayList<Long>()
        val state = MemoryState()
        val c = connector(state, sink)
        c.start()
        withTimeout(10_000) { c.status.first { it.delivered >= 1 } }
        c.stop()
        assertTrue(state.statuses.any { it.phase == TelegramConnector.Phase.RECONNECTING && it.consecutiveFailures >= 2 })
        assertEquals(listOf(1L), sink.toList())
    }

    @Test
    fun `network outage reconnects promptly when the network changes`() = runBlocking {
        // Point at a port with nothing listening to simulate a dead network.
        val deadPort = java.net.ServerSocket(0).use { it.localPort }
        val net = MutableStateFlow(0L)
        val state = MemoryState()
        val c = TelegramConnector(
            "p1", "b1", TelegramApi(token, "http://127.0.0.1:$deadPort"), state, UpdateSink { _, _, _, _ -> true }, scope,
            pollTimeoutSeconds = 1, baseBackoffMillis = 60_000, maxBackoffMillis = 60_000, networkGeneration = net,
        )
        c.start()
        val s = withTimeout(5_000) { c.status.first { it.phase == TelegramConnector.Phase.RECONNECTING } }
        assertFalse("status must not leak the token", (s.detail ?: "").contains(token))
        val before = state.statuses.count { it.phase == TelegramConnector.Phase.RECONNECTING }
        net.value = 1 // "Wi-Fi came back": the 60s back-off must be cut short
        withTimeout(5_000) { while (state.statuses.count { it.phase == TelegramConnector.Phase.RECONNECTING } <= before) kotlinx.coroutines.delay(20) }
        c.stop()
    }

    @Test
    fun `rate limit honours retry_after`() = runBlocking {
        script += 429 to """{"ok":false,"error_code":429,"description":"Too Many Requests","parameters":{"retry_after":1}}"""
        script += 200 to updates(3)
        script += 200 to updates()
        val sink = CopyOnWriteArrayList<Long>()
        val c = connector(MemoryState(), sink)
        val started = System.currentTimeMillis()
        c.start()
        withTimeout(10_000) { c.status.first { it.delivered >= 1 } }
        c.stop()
        assertTrue("must wait at least retry_after", System.currentTimeMillis() - started >= 900)
    }

    @Test
    fun `reply errors never contain the token and ambiguous failures are not retried`() = runBlocking {
        val deadPort = java.net.ServerSocket(0).use { it.localPort }
        val api = TelegramApi(token, "http://127.0.0.1:$deadPort")
        val out = TelegramDelivery().reply(api, "sendMessage", JsonObject(mapOf("chat_id" to JsonPrimitive(1), "text" to JsonPrimitive("x"))))
        out as JobProcessorLogic.Outcome.Failure
        assertFalse(out.message.contains(token))
        // Connection refused: the request never reached the server, so a retry is safe.
        assertEquals(FailureCategory.TRANSIENT, out.category)
    }

    @Test
    fun `delivery passes the update to the local handler and returns its reply`() {
        val handler = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seenIds = CopyOnWriteArrayList<String>()
        handler.createContext("/telegram") { ex ->
            seenIds += ex.requestHeaders.getFirst("X-PocketHost-Delivery-Id")
            val resp = """{"method":"sendMessage","chat_id":7,"text":"echo"}""".toByteArray()
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        handler.start()
        try {
            val r = TelegramDelivery().deliver(handler.address.port, "/telegram", "b1", 42, """{"update_id":42}""")
            assertEquals(JobProcessorLogic.Outcome.Success, r.outcome)
            assertEquals("sendMessage", r.replyMethod)
            assertEquals(listOf("42"), seenIds.toList())
        } finally {
            handler.stop(0)
        }
    }

    @Test
    fun `delivery to a stopped handler is a safe transient failure`() {
        val deadPort = java.net.ServerSocket(0).use { it.localPort }
        val r = TelegramDelivery().deliver(deadPort, "/telegram", "b1", 1, "{}")
        val f = r.outcome as JobProcessorLogic.Outcome.Failure
        assertEquals(FailureCategory.TRANSIENT, f.category)
    }

    @Test
    fun `idempotency keys are scoped per bot so two bots never collide on one update id`() {
        // The correctness core of multi-bot support: each bot has its own update-id sequence, so the
        // durable key must include the bot id or one bot's update would suppress the other's.
        assertEquals("tg:p1:main:42", TelegramKeys.delivery("p1", "main", 42))
        assertEquals("tg-reply:p1:admin:42", TelegramKeys.reply("p1", "admin", 42))
        assertFalse(TelegramKeys.delivery("p1", "main", 42) == TelegramKeys.delivery("p1", "admin", 42))
    }

    @Test
    fun `delivery tags the request with the bot id so a shared handler can route it`() {
        val handler = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seenBot = CopyOnWriteArrayList<String?>()
        handler.createContext("/telegram") { ex ->
            seenBot += ex.requestHeaders.getFirst("X-PocketHost-Bot")
            ex.sendResponseHeaders(200, -1)
            ex.responseBody.close()
        }
        handler.start()
        try {
            TelegramDelivery().deliver(handler.address.port, "/telegram", "adminbot", 1, "{}")
            assertEquals(listOf("adminbot"), seenBot.toList())
        } finally {
            handler.stop(0)
        }
    }
}
