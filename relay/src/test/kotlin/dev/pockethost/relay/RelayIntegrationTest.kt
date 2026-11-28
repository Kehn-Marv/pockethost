package dev.pockethost.relay

import com.sun.net.httpserver.HttpServer
import dev.pockethost.core.gateway.ClientGuard
import dev.pockethost.core.gateway.GatewayHandler
import dev.pockethost.core.gateway.TokenAuthenticator
import dev.pockethost.core.gateway.Upstream
import dev.pockethost.core.tunnel.ProbeRegistry
import dev.pockethost.core.tunnel.TunnelClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.CompletableDeferred
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import kotlin.random.Random

/**
 * The full public path over real sockets: public HTTP client -> relay -> WebSocket tunnel (OkHttp
 * client, independent implementation) -> phone gateway (auth) -> workload, and back.
 */
class RelayIntegrationTest {

    private val deviceToken = "device-token-for-tests-0123456789"
    private val serviceToken = "service-access-token-abcdef"
    private lateinit var workload: HttpServer
    private lateinit var relay: Relay
    private lateinit var client: TunnelClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before
    fun setUp() {
        workload = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        workload.createContext("/") { ex ->
            val body = ex.requestBody.readBytes()
            val resp = if (ex.requestURI.path == "/big") {
                ByteArray(1_500_000) { (it % 251).toByte() }
            } else {
                ("path=" + ex.requestURI + " len=" + body.size + " fwd=" + ex.requestHeaders.getFirst("X-Forwarded-Prefix") +
                    " sha=" + sha(body) + " xff=" + ex.requestHeaders.getFirst("X-Forwarded-For")).toByteArray()
            }
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        workload.start()

        relay = Relay(
            RelayConfig(
                bindAddress = InetAddress.getLoopbackAddress(),
                port = 0,
                devices = mapOf("phone1" to Relay.sha256(deviceToken)),
                publicBase = "http://127.0.0.1:PORT",
            ),
        ).start()
        // publicBase needs the bound port; rebuild with the real one.
        val port = relay.boundPort
        relay.close()
        relay = Relay(
            RelayConfig(
                bindAddress = InetAddress.getLoopbackAddress(),
                port = port,
                devices = mapOf("phone1" to Relay.sha256(deviceToken)),
                publicBase = "http://127.0.0.1:$port",
            ),
        ).start()
    }

    @After
    fun tearDown() {
        runCatching { client.stop() }
        scope.cancel()
        relay.close()
        workload.stop(0)
    }

    /** Replaces the relay with one on the same port whose config is adjusted by [configure]. */
    private fun restartRelay(configure: (RelayConfig) -> RelayConfig) {
        val port = relay.boundPort
        relay.close()
        relay = Relay(
            configure(RelayConfig(InetAddress.getLoopbackAddress(), port, mapOf("phone1" to Relay.sha256(deviceToken)), "http://127.0.0.1:$port")),
        ).start()
    }

    /** A raw request, so the Host header and repeated headers can be set exactly. */
    private fun rawGet(path: String, host: String, extraHeaders: String = ""): String =
        Socket("127.0.0.1", relay.boundPort).use { s ->
            s.soTimeout = 15_000
            s.getOutputStream().write(
                "GET $path HTTP/1.1\r\nHost: $host\r\nAuthorization: Bearer $serviceToken\r\nConnection: close\r\n$extraHeaders\r\n"
                    .toByteArray(Charsets.ISO_8859_1),
            )
            s.getOutputStream().flush()
            s.getInputStream().readBytes().decodeToString()
        }

    private fun startPhone(token: String = deviceToken, verify: Boolean = true, serviceName: String = "api"): TunnelClient {
        val probes = ProbeRegistry()
        val handler = GatewayHandler(
            serviceName = serviceName,
            upstream = { Upstream(port = workload.address.port) },
            auth = TokenAuthenticator(serviceToken),
            guard = ClientGuard(),
            localResponder = probes::respond,
        )
        client = TunnelClient(
            relayUrl = "ws://127.0.0.1:${relay.boundPort}/v1/tunnel",
            token = token,
            services = { mapOf(serviceName to handler) },
            scope = scope,
            probes = probes,
            baseBackoffMillis = 100,
            maxBackoffMillis = 500,
            random = Random(1),
            verify = verify,
        )
        client.start()
        return client
    }

    private fun request(path: String, auth: Boolean = true, method: String = "GET", body: ByteArray? = null): Pair<Int, ByteArray> {
        val c = URL("http://127.0.0.1:${relay.boundPort}$path").openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 5_000
        c.readTimeout = 15_000
        if (auth) c.setRequestProperty("Authorization", "Bearer $serviceToken")
        if (body != null) {
            c.doOutput = true
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
        }
        val code = c.responseCode
        val bytes = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
        return code to bytes
    }

    @Test
    fun `public request reaches the workload through the tunnel with auth enforced on the phone`() = runBlocking {
        val c = startPhone()
        val s = withTimeout(10_000) { c.status.first { it.phase == TunnelClient.Phase.CONNECTED } }
        assertEquals("http://127.0.0.1:${relay.boundPort}/d/phone1/api/", s.publicUrls["api"])

        val (deniedCode, _) = request("/d/phone1/api/hello", auth = false)
        assertEquals("the phone's gateway must challenge unauthenticated public requests", 401, deniedCode)

        val (code, body) = request("/d/phone1/api/hello?x=1")
        assertEquals(200, code)
        val text = body.decodeToString()
        assertTrue(text, text.startsWith("path=/hello?x=1 "))
        assertTrue("relay must announce the stripped prefix: $text", text.contains("fwd=/d/phone1/api"))
    }

    @Test
    fun `public url is only reported verified after an end to end probe`() = runBlocking {
        val c = startPhone()
        val s = withTimeout(15_000) { c.status.first { it.verified } }
        assertEquals(TunnelClient.Phase.CONNECTED, s.phase)
    }

    @Test
    fun `large bodies stream both ways under flow control`() = runBlocking {
        val c = startPhone(verify = false)
        withTimeout(10_000) { c.status.first { it.phase == TunnelClient.Phase.CONNECTED } }
        val upload = Random(7).nextBytes(900_000)
        val (code, body) = request("/d/phone1/api/upload", method = "POST", body = upload)
        assertEquals(200, code)
        assertTrue(body.decodeToString().contains("len=900000 "))
        assertTrue(body.decodeToString().contains("sha=${sha(upload)}"))

        val (bigCode, big) = request("/d/phone1/api/big")
        assertEquals(200, bigCode)
        assertEquals(1_500_000, big.size)
        assertTrue(big.withIndex().all { (i, b) -> b == (i % 251).toByte() })
    }

    @Test
    fun `offline device and unknown routes are reported honestly`() {
        val (offline, _) = request("/d/phone1/api/x")
        assertEquals(502, offline)
        val (unknown, _) = request("/nothing-here")
        assertEquals(404, unknown)
    }

    @Test
    fun `bad device token is refused and reported as an auth failure`() = runBlocking {
        val c = startPhone(token = "wrong-token")
        val s = withTimeout(10_000) { c.status.first { it.phase == TunnelClient.Phase.AUTH_FAILED } }
        assertTrue(s.detail!!.contains("401"))
        assertTrue(relay.connectedDevices().isEmpty())
    }

    @Test
    fun `phone reconnects after the relay restarts`() = runBlocking {
        val c = startPhone(verify = false)
        withTimeout(10_000) { c.status.first { it.phase == TunnelClient.Phase.CONNECTED } }
        val port = relay.boundPort
        relay.close()
        withTimeout(10_000) { c.status.first { it.phase == TunnelClient.Phase.RECONNECTING } }
        relay = Relay(
            RelayConfig(InetAddress.getLoopbackAddress(), port, mapOf("phone1" to Relay.sha256(deviceToken)), "http://127.0.0.1:$port"),
        ).start()
        withTimeout(15_000) { c.status.first { it.phase == TunnelClient.Phase.CONNECTED } }
        val (code, _) = request("/d/phone1/api/after-restart")
        assertEquals(200, code)
    }

    @Test
    fun `concurrent public requests are multiplexed`() = runBlocking {
        val c = startPhone(verify = false)
        withTimeout(10_000) { c.status.first { it.phase == TunnelClient.Phase.CONNECTED } }
        val results = (1..12).map { i ->
            async(Dispatchers.IO) { request("/d/phone1/api/req$i") }
        }.map { it.await() }
        results.forEachIndexed { i, (code, body) ->
            assertEquals(200, code)
            assertTrue(body.decodeToString().startsWith("path=/req${i + 1} "))
        }
    }

    @Test
    fun `host routing serves the service root and names containing double hyphens`() = runBlocking {
        restartRelay { it.copy(hostSuffix = "relay.test") }
        val c = startPhone(verify = false, serviceName = "my--api")
        val s = withTimeout(10_000) { c.status.first { it.phase == TunnelClient.Phase.CONNECTED } }
        assertEquals("http://my--api--phone1.relay.test:${relay.boundPort}/", s.publicUrls["my--api"])
        val r = rawGet("/", "my--api--phone1.relay.test")
        assertTrue("the service's root page must be served, not the relay banner: $r", r.contains("path=/ "))
        val tunnelPath = rawGet("/v1/tunnel", "my--api--phone1.relay.test")
        assertTrue("a host-routed /v1/tunnel belongs to the service: $tunnelPath", tunnelPath.contains("path=/v1/tunnel "))
    }

    @Test
    fun `behind a trusted proxy only the last forwarded address is used`() = runBlocking {
        restartRelay { it.copy(trustForwardedFor = true) }
        val c = startPhone(verify = false)
        withTimeout(10_000) { c.status.first { it.phase == TunnelClient.Phase.CONNECTED } }
        val r = rawGet("/d/phone1/api/who", "127.0.0.1", "X-Forwarded-For: 6.6.6.6\r\nX-Forwarded-For: 198.51.100.1, 203.0.113.7\r\n")
        assertTrue(r, r.contains("xff=203.0.113.7"))
    }

    @Test
    fun `an authenticated tunnel that never sends HELLO is closed`() = runBlocking {
        restartRelay { it.copy(headerTimeoutMillis = 500) }
        val closed = CompletableDeferred<String>()
        val ws = OkHttpClient().newWebSocket(
            Request.Builder().url("ws://127.0.0.1:${relay.boundPort}/v1/tunnel").header("Authorization", "Bearer $deviceToken").build(),
            object : WebSocketListener() {
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    closed.complete("closing $code $reason")
                    webSocket.close(1000, null)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    closed.complete("failure ${t.message}")
                }
            },
        )
        val outcome = withTimeout(5_000) { closed.await() }
        ws.cancel()
        assertTrue(outcome, outcome.startsWith("closing 1002"))
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}
