package dev.pockethost.core.tunnel

import dev.pockethost.core.gateway.GatewayHandler
import dev.pockethost.core.gateway.HttpHead
import dev.pockethost.core.reliability.RetryPolicy
import dev.pockethost.core.telegram.await
import dev.pockethost.core.util.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.random.Random

@Serializable
data class HelloMessage(val version: Int = 1, val services: List<String>, val client: String = "pockethost-android")

@Serializable
data class ReadyMessage(val deviceId: String, val publicUrls: Map<String, String> = emptyMap(), val rejected: List<String> = emptyList())

@Serializable
data class OpenMessage(val service: String, val client: String = "unknown")

@Serializable
data class ErrorMessage(val code: String, val message: String)

/**
 * Answers reachability probes for the tunnel. A probe is a request to
 * `/.well-known/pockethost-probe/<nonce>` that the phone itself issued through the public URL; if
 * it arrives back through the tunnel, the public endpoint is proven to work end to end.
 */
class ProbeRegistry {
    private val pending = ConcurrentHashMap.newKeySet<String>()

    fun newNonce(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }.also { pending += it }

    fun forget(nonce: String) = pending.remove(nonce)

    /** Use as a [GatewayHandler] local responder. Unknown nonces fall through to normal handling. */
    fun respond(head: HttpHead): ByteArray? {
        if (!head.path.startsWith(PREFIX)) return null
        val nonce = head.path.removePrefix(PREFIX)
        if (nonce !in pending) return null
        val body = nonce.toByteArray()
        return ("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray() + body
    }

    companion object {
        const val PREFIX = "/.well-known/pockethost-probe/"
    }
}

/**
 * Phone side of the relay tunnel: keeps one outbound WebSocket to the user's relay, serves streams
 * the relay opens through the per-service [GatewayHandler]s (so authentication happens on the
 * phone), and reconnects with jittered back-off, immediately on network change.
 *
 * The status only reports a public URL as working after a probe has travelled
 * public internet -> relay -> tunnel -> phone and back.
 */
class TunnelClient(
    private val relayUrl: String,
    private val token: String,
    private val services: () -> Map<String, GatewayHandler>,
    private val scope: CoroutineScope,
    val probes: ProbeRegistry = ProbeRegistry(),
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS) // WebSocket: no read timeout; liveness via pings
        .pingInterval(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build(),
    private val networkGeneration: StateFlow<Long>? = null,
    private val clock: Clock = Clock.System,
    private val random: Random = Random.Default,
    private val maxBackoffMillis: Long = 60_000,
    private val baseBackoffMillis: Long = 1_000,
    /** Skip public verification (for relays the phone cannot reach itself, e.g. some NAT setups). */
    private val verify: Boolean = true,
) {
    enum class Phase { DISABLED, CONNECTING, CONNECTED, RECONNECTING, AUTH_FAILED }

    data class Status(
        val phase: Phase = Phase.DISABLED,
        val detail: String? = null,
        val deviceId: String? = null,
        val publicUrls: Map<String, String> = emptyMap(),
        /** True only after an end-to-end probe succeeded for every service the relay accepted. */
        val verified: Boolean = false,
        /** Services whose public URL passed the end-to-end probe in this session. */
        val verifiedServices: Set<String> = emptySet(),
        val connectedSince: Long? = null,
        val failures: Int = 0,
        val activeStreams: Int = 0,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()
    @Volatile private var loop: Job? = null
    @Volatile private var socket: WebSocket? = null

    fun start() {
        if (loop?.isActive == true) return
        loop = scope.launch { run() }
    }

    fun stop() {
        loop?.cancel()
        loop = null
        socket?.close(1000, "stopped")
        socket = null
        _status.value = Status(Phase.DISABLED)
    }

    /** Re-announces services (for example after a project's exposure changed) by reconnecting. */
    fun refresh() {
        socket?.close(1000, "services changed")
    }

    private suspend fun run() {
        val backoff = RetryPolicy(maxAttempts = Int.MAX_VALUE, baseDelayMillis = baseBackoffMillis, maxDelayMillis = maxBackoffMillis)
        var failures = 0
        while (scope.isActive) {
            val gen = networkGeneration?.value
            _status.value = _status.value.copy(phase = if (failures == 0) Phase.CONNECTING else Phase.RECONNECTING, verified = false)
            val outcome = try {
                session()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SessionEnd.Failed("${e::class.simpleName}: ${e.message}")
            }
            when (outcome) {
                is SessionEnd.Auth -> {
                    _status.value = Status(Phase.AUTH_FAILED, detail = outcome.message)
                    return
                }
                is SessionEnd.Failed -> {
                    failures = if (outcome.afterConnected) 1 else failures + 1
                    val wait = backoff.delayFor(failures.coerceAtMost(30), random) ?: maxBackoffMillis
                    _status.value = _status.value.copy(
                        phase = Phase.RECONNECTING, detail = outcome.message, failures = failures,
                        publicUrls = emptyMap(), verified = false, connectedSince = null,
                    )
                    waitOrNetworkChange(wait, gen)
                }
            }
        }
    }

    private sealed interface SessionEnd {
        data class Auth(val message: String) : SessionEnd
        data class Failed(val message: String, val afterConnected: Boolean = false) : SessionEnd
    }

    private suspend fun session(): SessionEnd {
        val done = CompletableDeferred<SessionEnd>()
        var mux: TunnelMux? = null
        var readyAt = 0L
        val handlers = services()

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val m = TunnelMux(
                    sendRaw = { bytes -> webSocket.send(bytes.toByteString()) },
                    onOpen = { stream, info -> serveStream(stream, info, handlers) },
                    onControl = { frame -> onControl(frame, webSocket) { readyAt = it } },
                )
                mux = m
                val hello = HelloMessage(services = handlers.keys.sorted())
                m.sendFrame(FrameType.HELLO, 0, json.encodeToString(HelloMessage.serializer(), hello).toByteArray())
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                try {
                    mux?.receive(bytes.toByteArray())
                    _status.value = _status.value.copy(activeStreams = mux?.openStreams ?: 0)
                } catch (e: Exception) {
                    webSocket.close(1002, "protocol error")
                    done.complete(SessionEnd.Failed("protocol error: ${e.message}", readyAt > 0))
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                webSocket.close(1003, "text frames are not part of the protocol")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                mux?.closeAll("tunnel closed")
                done.complete(SessionEnd.Failed("relay closed the connection ($code${if (reason.isNotEmpty()) ": $reason" else ""})", readyAt > 0))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                mux?.closeAll("tunnel failed")
                val code = response?.code
                response?.close()
                if (code == 401 || code == 403) {
                    done.complete(SessionEnd.Auth("The relay rejected this device's token (HTTP $code)"))
                } else {
                    done.complete(SessionEnd.Failed(code?.let { "relay refused the connection (HTTP $it)" } ?: "${t::class.simpleName}: ${t.message}", readyAt > 0))
                }
            }
        }

        val request = Request.Builder()
            .url(relayUrl)
            .header("Authorization", "Bearer $token")
            .header("X-PocketHost-Protocol", "1")
            .build()
        val ws = http.newWebSocket(request, listener)
        socket = ws
        try {
            return done.await()
        } finally {
            ws.cancel()
            socket = null
        }
    }

    private fun onControl(frame: Frame, ws: WebSocket, markReady: (Long) -> Unit) {
        when (frame.type) {
            FrameType.READY -> {
                val ready = json.decodeFromString(ReadyMessage.serializer(), frame.payload.decodeToString())
                val now = clock.nowMillis()
                markReady(now)
                _status.value = Status(
                    phase = Phase.CONNECTED,
                    detail = if (ready.rejected.isNotEmpty()) "Relay did not accept: ${ready.rejected.joinToString()}" else null,
                    deviceId = ready.deviceId,
                    publicUrls = ready.publicUrls,
                    verified = false,
                    connectedSince = now,
                )
                if (verify && ready.publicUrls.isNotEmpty()) scope.launch { verifyPublic(ready.publicUrls, now) }
            }
            FrameType.PING -> ws.send(FrameCodec.encode(FrameType.PONG, 0, frame.payload).toByteString())
            FrameType.ERROR -> {
                val err = runCatching { json.decodeFromString(ErrorMessage.serializer(), frame.payload.decodeToString()) }.getOrNull()
                _status.value = _status.value.copy(detail = err?.message ?: "relay error")
            }
            else -> Unit
        }
    }

    /**
     * Proves each public URL works by requesting it from the outside and seeing it arrive here.
     * Every service is probed separately, because each has its own route on the relay. [session]
     * is the connect time of the session that asked, so a slow probe from an older session never
     * writes into a newer one.
     */
    private suspend fun verifyPublic(urls: Map<String, String>, session: Long) {
        val ok = linkedSetOf<String>()
        val failed = mutableListOf<String>()
        for ((service, base) in urls) {
            val nonce = probes.newNonce()
            val passed = try {
                val url = base.trimEnd('/') + ProbeRegistry.PREFIX + nonce
                withTimeoutOrNull(20_000) {
                    http.newCall(Request.Builder().url(url).header("Cache-Control", "no-store").build()).await().use { r ->
                        r.isSuccessful && r.body.string() == nonce
                    }
                } == true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            } finally {
                probes.forget(nonce)
            }
            if (passed) ok += service else failed += service
            val s = _status.value
            if (s.phase != Phase.CONNECTED || s.connectedSince != session) return
            _status.value = s.copy(
                verifiedServices = ok.toSet(),
                verified = ok.size == urls.size,
                detail = if (failed.isEmpty()) s.detail else
                    "Connected to the relay, but the public URL for ${failed.joinToString { "'$it'" }} did not reach this phone",
            )
        }
    }

    private fun serveStream(stream: TunnelStream, infoJson: String, handlers: Map<String, GatewayHandler>) {
        val info = runCatching { json.decodeFromString(OpenMessage.serializer(), infoJson) }.getOrNull()
        val handler = info?.let { handlers[it.service] }
        if (handler == null) {
            stream.abort("unknown service")
            return
        }
        val t = Thread({
            // Streams arrive only over the TLS connection this phone opened to the relay URL the
            // user configured (the device token authenticates the phone; TLS authenticates the
            // relay). The relay rewrites all X-Forwarded-* headers itself, so they describe the
            // real public client and are kept here.
            handler.handle(stream.input, stream.output, info.client, "https", trustForwarded = true) { stream.output.close() }
        }, "tunnel-${info.service}-${stream.id}")
        t.isDaemon = true
        t.start()
    }

    private suspend fun waitOrNetworkChange(millis: Long, since: Long?) {
        val gen = networkGeneration
        if (gen == null || since == null) {
            delay(millis)
            return
        }
        withTimeoutOrNull(millis) { gen.first { it != since } }
    }
}
