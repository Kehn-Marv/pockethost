package dev.pockethost.core.gateway

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ServerSocketFactory

/** Where an authenticated request is sent. */
data class Upstream(val host: String = "127.0.0.1", val port: Int)

/**
 * The authenticated reverse proxy in front of a hosted service.
 *
 * It parses only the request head, enforces rate limits and authentication, strips the credential
 * and hop-by-hop headers, adds X-Forwarded-*, then pipes bytes in both directions. Upstream is
 * always asked to close after one response (`Connection: close`), so a well-behaved upstream sees
 * one request per authenticated connection. If an upstream ignores that header, further requests
 * pipelined on the same client connection pass through as raw bytes without being re-checked;
 * they can only come from a client that already presented a valid token on that connection.
 * WebSocket upgrades are passed through intact.
 *
 * The same handler serves LAN connections ([GatewayServer]) and relay tunnel streams, because it
 * works on any input/output stream pair.
 */
class GatewayHandler(
    val serviceName: String,
    private val upstream: () -> Upstream?,
    /** Shared by every listener and tunnel stream for this service; see [TokenAuthenticator.replace]. */
    val auth: TokenAuthenticator,
    private val guard: ClientGuard,
    val stats: TrafficStats = TrafficStats(),
    private val connectTimeoutMillis: Int = 5_000,
    private val idleTimeoutMillis: Int = 5 * 60_000,
    /** Answers a request locally instead of proxying (used for tunnel verification probes). */
    private val localResponder: (HttpHead) -> ByteArray? = { null },
) {
    /**
     * Handles one client connection. [clientAddress] is the client's IP address only (never with a
     * port: every connection has a new source port, so including it would make each connection a
     * new "client" and defeat rate limiting and lockout). [scheme] is "http" or "https".
     * Blocks until the exchange is finished; call from a dedicated thread.
     */
    fun handle(
        input: InputStream,
        output: OutputStream,
        clientAddress: String,
        scheme: String,
        /**
         * True only for connections from the user's authenticated relay. The relay's X-Forwarded-*
         * headers are then kept (they describe the real public client); from any other peer they are
         * stripped, because an untrusted client could forge them.
         */
        trustForwarded: Boolean = false,
        /**
         * Called once the request head has been read. LAN listeners use it to lift the short
         * header timeout, so a client that is quietly waiting for a slow response (or holding an
         * idle WebSocket) is not cut off. The exchange stays bounded by the upstream idle timeout.
         */
        afterHead: () -> Unit = {},
        closeClient: () -> Unit,
    ) {
        try {
            val parsed = try {
                HttpHead.read(input) ?: return
            } catch (e: HttpHead.Companion.Malformed) {
                respond(output, 400, "Bad Request", "Malformed request: ${e.message}\n")
                return
            } catch (e: SocketTimeoutException) {
                respond(output, 408, "Request Timeout", "Request head not received in time\n")
                return
            }
            runCatching { afterHead() }
            val (head, bodyStart) = parsed
            stats.request()

            when (guard.admit(clientAddress)) {
                ClientGuard.Verdict.ALLOW -> Unit
                ClientGuard.Verdict.RATE_LIMITED -> {
                    stats.reject()
                    respond(output, 429, "Too Many Requests", "Rate limit exceeded\n", listOf("Retry-After" to "1"))
                    return
                }
                ClientGuard.Verdict.LOCKED_OUT -> {
                    stats.reject()
                    respond(output, 429, "Too Many Requests", "Too many failed sign-ins; try again later\n", listOf("Retry-After" to "300"))
                    return
                }
            }

            localResponder(head)?.let {
                output.write(it)
                output.flush()
                return
            }

            val consumed = when (val r = auth.check(head)) {
                is TokenAuthenticator.Result.Allowed -> {
                    guard.recordAuthSuccess(clientAddress)
                    r.consumedHeader
                }
                TokenAuthenticator.Result.Missing -> {
                    stats.reject()
                    respond(output, 401, "Unauthorized", "This PocketHost service requires an access token\n", listOf("WWW-Authenticate" to "Basic realm=\"PocketHost: $serviceName\""))
                    return
                }
                TokenAuthenticator.Result.Invalid -> {
                    stats.reject()
                    guard.recordAuthFailure(clientAddress)
                    respond(output, 401, "Unauthorized", "Invalid access token\n", listOf("WWW-Authenticate" to "Basic realm=\"PocketHost: $serviceName\""))
                    return
                }
            }

            val target = upstream()
            if (target == null) {
                respond(output, 503, "Service Unavailable", "$serviceName is not running\n", listOf("Retry-After" to "5"))
                return
            }
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(target.host, target.port), connectTimeoutMillis)
            } catch (e: IOException) {
                runCatching { socket.close() }
                respond(output, 502, "Bad Gateway", "$serviceName is not accepting connections\n")
                return
            }
            socket.use { up ->
                up.soTimeout = idleTimeoutMillis
                val upgrade = head.isUpgrade
                val extra = buildList {
                    if (!trustForwarded) {
                        add("X-Forwarded-For" to clientAddress)
                        add("X-Forwarded-Proto" to scheme)
                        head.header("Host")?.let { add("X-Forwarded-Host" to it) }
                    } else if (!head.has("X-Forwarded-For")) {
                        add("X-Forwarded-For" to clientAddress)
                    }
                    add("Connection" to if (upgrade) "Upgrade" else "close")
                }
                val drop: (String) -> Boolean = { name ->
                    val lower = name.lowercase()
                    lower in HOP_BY_HOP && !(upgrade && lower == "upgrade") ||
                        (!trustForwarded && lower.startsWith("x-forwarded-")) ||
                        (consumed != null && name.equals(consumed, ignoreCase = true))
                }
                val upOut = up.getOutputStream()
                upOut.write(head.encode(extra, drop))
                if (bodyStart.isNotEmpty()) upOut.write(bodyStart)
                upOut.flush()
                stats.addIn(bodyStart.size.toLong())
                pipe(input, output, up)
            }
        } catch (_: IOException) {
            // Client or upstream went away; nothing to report.
        } finally {
            runCatching { closeClient() }
        }
    }

    /** Copies client→upstream on a helper thread and upstream→client on this one. */
    private fun pipe(clientIn: InputStream, clientOut: OutputStream, up: Socket) {
        val upIn = up.getInputStream()
        val upOut = up.getOutputStream()
        val t = Thread({
            var clientFailed = false
            try {
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = try {
                        clientIn.read(buf)
                    } catch (_: SocketTimeoutException) {
                        continue // a quiet client is not a failure; the exchange ends when either side closes
                    } catch (e: IOException) {
                        clientFailed = true
                        throw e
                    }
                    if (n == -1) break
                    upOut.write(buf, 0, n)
                    upOut.flush()
                    stats.addIn(n.toLong())
                }
            } catch (_: IOException) {
            } finally {
                if (clientFailed) {
                    // The client side broke mid-stream (a reset tunnel stream or a dropped LAN
                    // connection). Reset upstream instead of half-closing it, so a truncated
                    // request body can never look complete to the application.
                    runCatching {
                        up.setSoLinger(true, 0)
                        up.close()
                    }
                } else {
                    // Clean end of the client's data, or upstream stopped reading: half-close and
                    // keep relaying whatever response upstream still sends.
                    runCatching { up.shutdownOutput() }
                }
            }
        }, "gw-$serviceName-up")
        t.isDaemon = true
        t.start()
        try {
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = upIn.read(buf)
                if (n == -1) break
                clientOut.write(buf, 0, n)
                clientOut.flush()
                stats.addOut(n.toLong())
            }
        } catch (_: IOException) {
        }
    }

    private fun respond(out: OutputStream, code: Int, reason: String, body: String, headers: List<Pair<String, String>> = emptyList()) {
        val bytes = body.toByteArray()
        val sb = StringBuilder("HTTP/1.1 $code $reason\r\n")
        sb.append("Content-Type: text/plain; charset=utf-8\r\n")
        sb.append("Content-Length: ${bytes.size}\r\n")
        sb.append("Connection: close\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        for ((k, v) in headers) sb.append("$k: $v\r\n")
        sb.append("\r\n")
        runCatching {
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            out.write(bytes)
            out.flush()
        }
    }

    companion object {
        private val HOP_BY_HOP = setOf(
            "connection", "keep-alive", "proxy-connection", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "upgrade",
        )
    }
}

/**
 * A TCP listener that feeds connections into a [GatewayHandler]. Bind it to the Wi-Fi address for
 * LAN exposure or to a VPN address (Tailscale, WireGuard) for private-network exposure; it never
 * binds to every interface unless asked to.
 */
class GatewayServer(
    private val bindAddress: InetAddress,
    private val port: Int,
    private val handler: GatewayHandler,
    /** For TLS, pass an SSLServerSocketFactory; plain HTTP otherwise. */
    private val socketFactory: ServerSocketFactory = ServerSocketFactory.getDefault(),
    private val maxConnections: Int = 64,
    private val headerTimeoutMillis: Int = 10_000,
) : Closeable {

    private val tls = socketFactory is javax.net.ssl.SSLServerSocketFactory
    private val slots = Semaphore(maxConnections)
    private val open = Collections.synchronizedSet(HashSet<Socket>())
    private val pool = Executors.newCachedThreadPool(object : ThreadFactory {
        private val n = AtomicInteger()
        override fun newThread(r: Runnable) = Thread(r, "gw-${handler.serviceName}-${n.incrementAndGet()}").apply { isDaemon = true }
    })
    @Volatile private var server: ServerSocket? = null

    val boundPort: Int get() = server?.localPort ?: -1
    val isRunning: Boolean get() = server?.isClosed == false

    fun start(): GatewayServer {
        val s = socketFactory.createServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(bindAddress, port), 50)
        server = s
        val acceptor = Thread({ acceptLoop(s) }, "gw-${handler.serviceName}-accept")
        acceptor.isDaemon = true
        acceptor.start()
        return this
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val client = try {
                s.accept()
            } catch (_: IOException) {
                break
            }
            if (!slots.tryAcquire()) {
                runCatching {
                    client.getOutputStream().write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    client.close()
                }
                continue
            }
            open += client
            pool.execute {
                try {
                    client.soTimeout = headerTimeoutMillis
                    client.tcpNoDelay = true
                    val addr = (client.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: "unknown"
                    handler.handle(
                        client.getInputStream(), client.getOutputStream(), addr, if (tls) "https" else "http",
                        trustForwarded = false,
                        afterHead = { client.soTimeout = 0 },
                    ) {
                        client.close()
                    }
                } catch (_: Exception) {
                } finally {
                    open -= client
                    runCatching { client.close() }
                    slots.release()
                }
            }
        }
    }

    override fun close() {
        runCatching { server?.close() }
        synchronized(open) { open.forEach { runCatching { it.close() } } }
        pool.shutdownNow()
    }
}
