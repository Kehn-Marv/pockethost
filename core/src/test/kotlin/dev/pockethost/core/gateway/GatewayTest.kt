package dev.pockethost.core.gateway

import com.sun.net.httpserver.HttpServer
import dev.pockethost.core.util.MutableClock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

class GatewayTest {

    private val token = "gw-token-0123456789abcdef"
    private lateinit var upstream: HttpServer
    private val seenAuth = CopyOnWriteArrayList<String?>()
    private val seenTokenHeader = CopyOnWriteArrayList<String?>()
    private val seenForwardedFor = CopyOnWriteArrayList<String?>()
    private var gateway: GatewayServer? = null

    @Before
    fun setUp() {
        upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        upstream.createContext("/") { ex ->
            seenAuth += ex.requestHeaders.getFirst("Authorization")
            seenTokenHeader += ex.requestHeaders.getFirst("X-PocketHost-Token")
            seenForwardedFor += ex.requestHeaders.getFirst("X-Forwarded-For")
            val body = ex.requestBody.readBytes()
            val resp = ("echo:" + ex.requestMethod + ":" + ex.requestURI + ":" + body.decodeToString()).toByteArray()
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        upstream.start()
    }

    @After
    fun tearDown() {
        gateway?.close()
        upstream.stop(0)
    }

    private fun start(
        tokenValue: String? = token,
        guard: ClientGuard = ClientGuard(),
        upstreamPort: Int? = upstream.address.port,
    ): Int {
        val handler = GatewayHandler(
            serviceName = "api",
            upstream = { upstreamPort?.let { Upstream(port = it) } },
            auth = TokenAuthenticator(tokenValue),
            guard = guard,
        )
        val g = GatewayServer(InetAddress.getLoopbackAddress(), 0, handler).start()
        gateway = g
        return g.boundPort
    }

    private fun raw(port: Int, request: String): String = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = 5_000
        s.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
        s.getOutputStream().flush()
        s.getInputStream().readBytes().decodeToString()
    }

    private fun get(port: Int, path: String = "/", headers: String = "") =
        raw(port, "GET $path HTTP/1.1\r\nHost: phone.local\r\n$headers\r\n")

    @Test
    fun `missing token is challenged`() {
        val port = start()
        val r = get(port)
        assertTrue(r.startsWith("HTTP/1.1 401"))
        assertTrue(r.contains("WWW-Authenticate: Basic"))
        assertTrue("upstream must not be contacted", seenAuth.isEmpty())
    }

    @Test
    fun `bearer token is accepted and stripped before forwarding`() {
        val port = start()
        val r = get(port, "/hello?x=1", "Authorization: Bearer $token\r\n")
        assertTrue(r, r.startsWith("HTTP/1.1 200"))
        assertTrue(r.contains("echo:GET:/hello?x=1:"))
        assertNull("token must not reach the app", seenAuth.single())
        assertEquals("127.0.0.1", seenForwardedFor.single())
    }

    @Test
    fun `basic auth with any user works for browsers`() {
        val port = start()
        val basic = Base64.getEncoder().encodeToString("me:$token".toByteArray())
        assertTrue(get(port, headers = "Authorization: Basic $basic\r\n").startsWith("HTTP/1.1 200"))
    }

    @Test
    fun `pockethost token header leaves the app's own authorization untouched`() {
        val port = start()
        val r = get(port, headers = "X-PocketHost-Token: $token\r\nAuthorization: Bearer app-level-jwt\r\n")
        assertTrue(r.startsWith("HTTP/1.1 200"))
        assertEquals("Bearer app-level-jwt", seenAuth.single())
        assertNull(seenTokenHeader.single())
    }

    @Test
    fun `wrong token is rejected`() {
        val port = start()
        assertTrue(get(port, headers = "Authorization: Bearer nope\r\n").startsWith("HTTP/1.1 401"))
    }

    @Test
    fun `request body is streamed to the upstream`() {
        val port = start()
        val body = "hello-body"
        val r = raw(port, "POST /submit HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $token\r\nContent-Length: ${body.length}\r\n\r\n$body")
        assertTrue(r, r.contains("echo:POST:/submit:hello-body"))
    }

    @Test
    fun `smuggling attempt with both length headers is refused`() {
        val port = start()
        val r = raw(port, "POST / HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $token\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n")
        assertTrue(r.startsWith("HTTP/1.1 400"))
    }

    @Test
    fun `stopped service returns 503 and dead service 502`() {
        val p1 = start(upstreamPort = null)
        assertTrue(get(p1, headers = "Authorization: Bearer $token\r\n").startsWith("HTTP/1.1 503"))
        gateway?.close()
        val dead = java.net.ServerSocket(0).use { it.localPort }
        val p2 = start(upstreamPort = dead)
        assertTrue(get(p2, headers = "Authorization: Bearer $token\r\n").startsWith("HTTP/1.1 502"))
    }

    @Test
    fun `rate limit returns 429`() {
        val clock = MutableClock(0)
        val port = start(guard = ClientGuard(clock = clock, requestsPerSecond = 1.0, burst = 2.0))
        assertTrue(get(port, headers = "Authorization: Bearer $token\r\n").startsWith("HTTP/1.1 200"))
        assertTrue(get(port, headers = "Authorization: Bearer $token\r\n").startsWith("HTTP/1.1 200"))
        val limited = get(port, headers = "Authorization: Bearer $token\r\n")
        assertTrue(limited.startsWith("HTTP/1.1 429"))
        assertTrue(limited.contains("Retry-After"))
        clock.advanceBy(2_000)
        assertTrue(get(port, headers = "Authorization: Bearer $token\r\n").startsWith("HTTP/1.1 200"))
    }

    @Test
    fun `repeated bad tokens lock the client out even with a correct token`() {
        val clock = MutableClock(0)
        val port = start(guard = ClientGuard(clock = clock, requestsPerSecond = 1000.0, burst = 1000.0, maxAuthFailures = 3))
        repeat(3) { get(port, headers = "Authorization: Bearer wrong\r\n") }
        val r = get(port, headers = "Authorization: Bearer $token\r\n")
        assertTrue("locked out client is refused", r.startsWith("HTTP/1.1 429"))
        clock.advanceBy(5 * 60_000 + 1)
        assertTrue(get(port, headers = "Authorization: Bearer $token\r\n").startsWith("HTTP/1.1 200"))
    }

    @Test
    fun `forged forwarding headers from a LAN client are replaced`() {
        val port = start()
        get(port, headers = "Authorization: Bearer $token\r\nX-Forwarded-For: 6.6.6.6\r\n")
        assertEquals("the gateway must report the real peer, not the forged value", "127.0.0.1", seenForwardedFor.single())
    }

    @Test
    fun `open service needs no token`() {
        val port = start(tokenValue = null)
        assertTrue(get(port).startsWith("HTTP/1.1 200"))
    }

    @Test
    fun `head parser rejects junk and oversize`() {
        val port = start()
        assertTrue(raw(port, "NOT HTTP\r\n\r\n").startsWith("HTTP/1.1 400"))
        val huge = "GET / HTTP/1.1\r\nX-Big: " + "a".repeat(40_000) + "\r\n\r\n"
        assertTrue(raw(port, huge).startsWith("HTTP/1.1 400"))
    }

    @Test
    fun `replacing the token takes effect on a running listener`() {
        val handler = GatewayHandler("api", { Upstream(port = upstream.address.port) }, TokenAuthenticator(token), ClientGuard())
        val g = GatewayServer(InetAddress.getLoopbackAddress(), 0, handler).start()
        gateway = g
        val rotated = "rotated-token-abcdef0123456789"
        assertTrue(get(g.boundPort, headers = "Authorization: Bearer $token\r\n").startsWith("HTTP/1.1 200"))
        handler.auth.replace(rotated)
        assertTrue("old token must stop working", get(g.boundPort, headers = "Authorization: Bearer $token\r\n").startsWith("HTTP/1.1 401"))
        assertTrue(get(g.boundPort, headers = "Authorization: Bearer $rotated\r\n").startsWith("HTTP/1.1 200"))
    }

    @Test
    fun `client that pauses after the head is not cut off by the header timeout`() {
        val handler = GatewayHandler("api", { Upstream(port = upstream.address.port) }, TokenAuthenticator(token), ClientGuard())
        val g = GatewayServer(InetAddress.getLoopbackAddress(), 0, handler, headerTimeoutMillis = 300).start()
        gateway = g
        val r = Socket("127.0.0.1", g.boundPort).use { s ->
            s.soTimeout = 5_000
            val out = s.getOutputStream()
            out.write("POST /slow HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $token\r\nContent-Length: 10\r\n\r\nhello".toByteArray())
            out.flush()
            Thread.sleep(900) // well past the 300 ms header timeout
            out.write("world".toByteArray())
            out.flush()
            s.getInputStream().readBytes().decodeToString()
        }
        assertTrue(r, r.contains("echo:POST:/slow:helloworld"))
    }

    @Test
    fun `second request on the same connection is not forwarded on the first one's authentication`() {
        val port = start()
        // A pipelined second request without credentials after an authenticated first request.
        val r = raw(
            port,
            "GET /first HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer $token\r\n\r\n" +
                "GET /second HTTP/1.1\r\nHost: x\r\n\r\n",
        )
        assertTrue(r.contains("echo:GET:/first"))
        assertFalse("pipelined unauthenticated request must not be served", r.contains("echo:GET:/second"))
    }
}
