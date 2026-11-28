package dev.pockethost.relay

import dev.pockethost.core.gateway.ClientGuard
import dev.pockethost.core.gateway.HttpHead
import dev.pockethost.core.tunnel.ErrorMessage
import dev.pockethost.core.tunnel.FrameType
import dev.pockethost.core.tunnel.HelloMessage
import dev.pockethost.core.tunnel.OpenMessage
import dev.pockethost.core.tunnel.ReadyMessage
import dev.pockethost.core.tunnel.TunnelMux
import dev.pockethost.core.tunnel.TunnelStream
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import javax.net.ServerSocketFactory

/**
 * Relay configuration.
 *
 * @param devices device id -> SHA-256 (hex) of that device's token. The relay stores only hashes.
 * @param publicBase base URL clients use to reach this relay, e.g. `https://relay.example.com`.
 * @param hostSuffix when set, services are also routed by host name `<service>--<device>.<suffix>`,
 *   which needs wildcard DNS and a wildcard certificate but leaves request paths untouched.
 */
data class RelayConfig(
    val bindAddress: InetAddress,
    val port: Int,
    val devices: Map<String, String>,
    val publicBase: String,
    val hostSuffix: String? = null,
    val maxPublicConnections: Int = 512,
    val headerTimeoutMillis: Int = 10_000,
    val idleTimeoutMillis: Int = 5 * 60_000,
    val trustForwardedFor: Boolean = false,
    val socketFactory: ServerSocketFactory = ServerSocketFactory.getDefault(),
)

/**
 * The PocketHost relay: a connectivity bridge, never an execution host.
 *
 * Phones connect out to `/v1/tunnel` over a WebSocket and authenticate with a device token. Public
 * HTTP requests are matched to a connected phone and service and piped through a tunnel stream. The
 * relay does not authenticate public users itself: the phone's gateway does, so the relay never
 * holds service credentials. It does rate-limit and bound connections, because it is the part that
 * faces the internet.
 */
class Relay(private val config: RelayConfig) : Closeable {

    private val log = Logger.getLogger("pockethost.relay")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    inner class DeviceSession(val deviceId: String, val ws: WsConnection, val services: Set<String>) {
        val mux = TunnelMux(sendRaw = { ws.sendBinary(it) }, onControl = { onControl(this, it) })

        fun close(reason: String) {
            mux.closeAll(reason)
            ws.close(1000, reason)
        }
    }

    private val sessions = ConcurrentHashMap<String, DeviceSession>()
    private val guard = ClientGuard(requestsPerSecond = 50.0, burst = 100.0)
    private val slots = Semaphore(config.maxPublicConnections)
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "relay-worker").apply { isDaemon = true } }
    private val ticker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "relay-ticker").apply { isDaemon = true } }
    @Volatile private var server: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null

    val boundPort: Int get() = server?.localPort ?: -1

    fun connectedDevices(): Set<String> = sessions.keys.toSet()

    fun start(): Relay {
        val s = config.socketFactory.createServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(config.bindAddress, config.port), 200)
        server = s
        acceptThread = Thread({ acceptLoop(s) }, "relay-accept").apply { isDaemon = true; start() }
        // Liveness: ping every phone; drop sessions silent for too long so stale routes disappear.
        // Pings are written from the worker pool, never from the ticker thread, so one phone that
        // stops reading cannot stall liveness checks for every other phone.
        ticker.scheduleAtFixedRate({
            val now = System.currentTimeMillis()
            for (session in sessions.values) {
                if (now - session.ws.lastSeen > 90_000) {
                    log.info("device ${session.deviceId}: no traffic for 90s, dropping")
                    runCatching { pool.execute { dropSession(session, "timeout") } }
                } else {
                    runCatching { pool.execute { session.ws.ping() } }
                }
            }
        }, 20, 20, TimeUnit.SECONDS)
        log.info("relay listening on ${config.bindAddress.hostAddress}:${s.localPort}, public base ${config.publicBase}")
        return this
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val socket = try { s.accept() } catch (_: IOException) { break }
            if (!slots.tryAcquire()) {
                runCatching { socket.close() }
                continue
            }
            pool.execute {
                try {
                    handle(socket)
                } catch (_: Exception) {
                } finally {
                    slots.release()
                }
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = config.headerTimeoutMillis
        socket.tcpNoDelay = true
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        val (head, rest) = try {
            HttpHead.read(input) ?: return socket.close()
        } catch (e: Exception) {
            simple(output, 400, "Bad Request", "Malformed request\n")
            socket.close()
            return
        }
        val client = clientAddress(socket, head)

        when (guard.admit(client)) {
            ClientGuard.Verdict.ALLOW -> Unit
            ClientGuard.Verdict.RATE_LIMITED -> {
                simple(output, 429, "Too Many Requests", "Slow down\n", listOf("Retry-After" to "1"))
                socket.close()
                return
            }
            ClientGuard.Verdict.LOCKED_OUT -> {
                simple(output, 429, "Too Many Requests", "Too many failed device sign-ins; try again later\n", listOf("Retry-After" to "300"))
                socket.close()
                return
            }
        }
        // A host-routed request belongs to the service even when its path is "/" or "/v1/tunnel".
        val route = hostRoute(head)
        if (route == null && head.path == TUNNEL_PATH) {
            handleTunnel(socket, head, output, client)
            return
        }
        if (route == null && (head.path == "/" || head.path == "/healthz")) {
            simple(output, 200, "OK", "PocketHost relay. ${sessions.size} device(s) connected.\n")
            socket.close()
            return
        }
        val target = route ?: pathRoute(head)
        if (target == null) {
            simple(output, 404, "Not Found", "No such PocketHost service\n")
            socket.close()
            return
        }
        handleRouted(socket, input, output, head, rest, target, client)
    }

    private fun handleRouted(socket: Socket, input: InputStream, output: OutputStream, head: HttpHead, rest: ByteArray, route: Route, client: String) {
        val session = sessions[route.device]
        if (session == null || route.service !in session.services) {
            simple(output, 502, "Bad Gateway", "The phone hosting this service is offline or not sharing it\n", listOf("Retry-After" to "10"))
            socket.close()
            return
        }
        proxy(socket, input, output, head.withTarget(route.forwardTarget), rest, session, route, client)
    }

    private fun handleTunnel(socket: Socket, head: HttpHead, output: OutputStream, client: String) {
        val token = head.header("Authorization")?.takeIf { it.startsWith("Bearer ", true) }?.substring(7)?.trim()
        val deviceId = token?.let { t ->
            val hash = sha256(t)
            config.devices.entries.firstOrNull { MessageDigest.isEqual(it.value.toByteArray(), hash.toByteArray()) }?.key
        }
        if (deviceId == null) {
            // Counted towards the same lockout as other failures from this address.
            guard.recordAuthFailure(client)
            log.warning("tunnel connection from $client refused: ${if (token == null) "no device token" else "unknown device token"}")
            simple(output, 401, "Unauthorized", "Unknown device token\n")
            socket.close()
            return
        }
        guard.recordAuthSuccess(client)
        if (!WsConnection.accept(head, output)) {
            simple(output, 400, "Bad Request", "Expected a WebSocket upgrade\n")
            socket.close()
            return
        }
        val ws = WsConnection(socket)
        // First message must be HELLO within headerTimeoutMillis of the upgrade, so an
        // authenticated connection that never says HELLO cannot hold a connection slot forever.
        // A hard deadline (not just the per-read socket timeout, which WebSocket pings would
        // keep resetting).
        val helloReceived = java.util.concurrent.atomic.AtomicBoolean(false)
        val deadline = runCatching {
            ticker.schedule({ if (!helloReceived.get()) ws.close(1002, "no hello") }, config.headerTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        }.getOrNull()
        val first = runCatching { ws.readMessage() }.getOrNull()
        helloReceived.set(true)
        deadline?.cancel(false)
        if (first == null) return ws.close(1002, "no hello")
        socket.soTimeout = 0 // from here on, liveness is handled by pings
        val frame = runCatching { dev.pockethost.core.tunnel.FrameCodec.decode(first) }.getOrNull()
        if (frame == null || frame.type != FrameType.HELLO) return ws.close(1002, "expected HELLO")
        val hello = runCatching { json.decodeFromString(HelloMessage.serializer(), frame.payload.decodeToString()) }.getOrNull()
        if (hello == null || hello.version != 1) {
            ws.sendBinary(dev.pockethost.core.tunnel.FrameCodec.encode(FrameType.ERROR, 0, json.encodeToString(ErrorMessage.serializer(), ErrorMessage("version", "unsupported protocol version")).toByteArray()))
            return ws.close(1002, "unsupported version")
        }
        val accepted = hello.services.filter { SERVICE.matches(it) }.toSet()
        val session = DeviceSession(deviceId, ws, accepted)
        sessions.put(deviceId, session)?.let {
            log.info("device $deviceId reconnected; closing its previous session")
            it.close("replaced by a new connection")
        }
        val ready = ReadyMessage(
            deviceId = deviceId,
            publicUrls = accepted.associateWith { publicUrl(deviceId, it) },
            rejected = hello.services.filterNot { SERVICE.matches(it) },
        )
        session.mux.sendFrame(FrameType.READY, 0, json.encodeToString(ReadyMessage.serializer(), ready).toByteArray())
        log.info("device $deviceId connected with services ${accepted.sorted()}")
        try {
            while (true) {
                val msg = ws.readMessage() ?: break
                session.mux.receive(msg)
            }
        } catch (e: Exception) {
            log.info("device $deviceId session ended: ${e.message}")
        } finally {
            dropSession(session, "tunnel closed")
        }
    }

    private fun dropSession(session: DeviceSession, reason: String) {
        sessions.remove(session.deviceId, session)
        session.close(reason)
    }

    private fun onControl(session: DeviceSession, frame: dev.pockethost.core.tunnel.Frame) {
        when (frame.type) {
            FrameType.PING -> session.mux.sendFrame(FrameType.PONG, 0, frame.payload)
            else -> Unit
        }
    }

    private fun proxy(
        socket: Socket, input: InputStream, output: OutputStream, head: HttpHead, rest: ByteArray,
        session: DeviceSession, route: Route, client: String,
    ) {
        val stream: TunnelStream = try {
            session.mux.open(json.encodeToString(OpenMessage.serializer(), OpenMessage(route.service, client)))
        } catch (e: IOException) {
            simple(output, 503, "Service Unavailable", "The phone is busy; try again\n", listOf("Retry-After" to "2"))
            socket.close()
            return
        }
        socket.soTimeout = config.idleTimeoutMillis
        val extra = buildList {
            add("X-Forwarded-For" to client)
            add("X-Forwarded-Proto" to if (config.publicBase.startsWith("https")) "https" else "http")
            head.header("Host")?.let { add("X-Forwarded-Host" to it) }
            route.prefix?.let { add("X-Forwarded-Prefix" to it) }
        }
        // Set once the phone has ended the response; the public socket is then closed on purpose,
        // so the upload reader's resulting error is expected and must not reset the stream.
        val responseDone = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            stream.output.write(head.encode(extra, drop = { it.lowercase().startsWith("x-forwarded-") }))
            if (rest.isNotEmpty()) stream.output.write(rest)
            val up = Thread({
                var clean = false
                try {
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = try {
                            input.read(buf)
                        } catch (_: java.net.SocketTimeoutException) {
                            // A quiet client (waiting for a long response, or an SSE stream) is
                            // not an error. The exchange ends when the phone ends its side.
                            continue
                        }
                        if (n == -1) break
                        stream.output.write(buf, 0, n)
                    }
                    clean = true
                } catch (_: IOException) {
                } finally {
                    if (clean || responseDone.get()) {
                        runCatching { stream.output.close() } // END: the request is complete
                    } else {
                        // RESET, never END, so a broken upload cannot look like a complete one.
                        runCatching { stream.abort("public client connection failed") }
                    }
                }
            }, "relay-up")
            up.isDaemon = true
            up.start()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = stream.input.read(buf)
                if (n == -1) break
                output.write(buf, 0, n)
                output.flush()
            }
            responseDone.set(true)
        } catch (_: IOException) {
            stream.abort("public client went away")
        } finally {
            runCatching { socket.close() }
        }
    }

    private data class Route(val device: String, val service: String, val forwardTarget: String, val prefix: String?)

    /**
     * Host-based route `<service>--<device>.<suffix>`. The label is split at its last `--`: device
     * ids never contain `--` (see [DEVICE_ID]), while service names may.
     */
    private fun hostRoute(head: HttpHead): Route? {
        val suffix = config.hostSuffix ?: return null
        val host = head.header("Host")?.substringBefore(':')?.lowercase() ?: return null
        if (!host.endsWith(".$suffix")) return null
        val label = host.removeSuffix(".$suffix")
        val cut = label.lastIndexOf("--")
        if (cut <= 0 || cut + 2 >= label.length) return null
        return Route(label.substring(cut + 2), label.substring(0, cut), head.target, null)
    }

    /** Path-based route `/d/<device>/<service>/rest`; the prefix is stripped before forwarding. */
    private fun pathRoute(head: HttpHead): Route? {
        val m = PATH_ROUTE.find(head.target) ?: return null
        val device = m.groupValues[1]
        val service = m.groupValues[2]
        val remainder = m.groupValues[3].ifEmpty { "/" }.let { if (it.startsWith("/")) it else "/$it" }
        return Route(device, service, remainder, "/d/$device/$service")
    }

    /**
     * The URL announced to the phone. Host-based when configured and the name fits in one DNS label
     * (63 characters); otherwise path-based, which always works.
     */
    private fun publicUrl(device: String, service: String): String {
        val suffix = config.hostSuffix
        val label = "$service--$device"
        if (suffix != null && label.length <= 63 && DEVICE_ID.matches(device)) {
            val base = runCatching { java.net.URI(config.publicBase) }.getOrNull()
            val scheme = base?.scheme ?: config.publicBase.substringBefore("://")
            val port = base?.port?.takeIf { it > 0 }?.let { ":$it" } ?: ""
            return "$scheme://$label.$suffix$port/"
        }
        return config.publicBase.trimEnd('/') + "/d/$device/$service/"
    }

    private fun clientAddress(socket: Socket, head: HttpHead): String {
        val direct = (socket.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: "unknown"
        if (!config.trustForwardedFor) return direct
        // The trusted proxy appends the address it saw, so only the last entry of the last
        // X-Forwarded-For header is trustworthy; anything earlier may come from the client.
        val last = head.headers.lastOrNull { it.first.equals("X-Forwarded-For", ignoreCase = true) }?.second
        return last?.split(',')?.lastOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: direct
    }

    private fun simple(out: OutputStream, code: Int, reason: String, body: String, headers: List<Pair<String, String>> = emptyList()) {
        val bytes = body.toByteArray()
        val h = StringBuilder("HTTP/1.1 $code $reason\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n")
        headers.forEach { (k, v) -> h.append("$k: $v\r\n") }
        h.append("\r\n")
        runCatching {
            out.write(h.toString().toByteArray(Charsets.ISO_8859_1))
            out.write(bytes)
            out.flush()
        }
    }

    override fun close() {
        runCatching { server?.close() }
        // On Linux, closing a server socket that another thread is blocked on in accept() only
        // marks it closed; the port is released when that thread wakes up. Wait for it, so that a
        // relay started on the same port right after this returns does not fail with "Address
        // already in use" (Windows releases the port at once, which hid this in local test runs).
        acceptThread?.takeIf { it !== Thread.currentThread() }?.let { runCatching { it.join(5_000) } }
        sessions.values.forEach { it.close("relay shutting down") }
        sessions.clear()
        ticker.shutdownNow()
        pool.shutdownNow()
    }

    companion object {
        const val TUNNEL_PATH = "/v1/tunnel"

        /**
         * Device ids: lowercase letters and digits in hyphen-separated groups, at most 32
         * characters. No `--` and no uppercase, so an id survives host-name routing unchanged.
         */
        val DEVICE_ID = Regex("^(?=.{1,32}$)[a-z0-9]+(-[a-z0-9]+)*$")
        private val SERVICE = Regex("^[a-z0-9][a-z0-9-]{0,38}[a-z0-9]?$")
        private val PATH_ROUTE = Regex("^/d/([A-Za-z0-9_-]{1,64})/([a-z0-9-]{1,40})(/[^#]*|\\?[^#]*)?$")

        fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
