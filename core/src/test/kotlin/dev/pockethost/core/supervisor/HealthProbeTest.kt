package dev.pockethost.core.supervisor

import dev.pockethost.core.log.LogLevel
import dev.pockethost.core.manifest.HealthSpec
import dev.pockethost.core.manifest.HealthType
import dev.pockethost.core.runtime.OutputLine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class HealthProbeTest {

    private fun serveOnce(status: String): Int {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            server.use { s ->
                s.accept().use { client ->
                    val input = client.getInputStream().bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    client.getOutputStream().write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }
        }
        return server.localPort
    }

    @Test
    fun `http probe passes on 200`() = runBlocking {
        val port = serveOnce("200 OK")
        assertTrue(SocketHealthProbe().check(HealthSpec(type = HealthType.HTTP, path = "/healthz", timeoutSeconds = 2), port))
    }

    @Test
    fun `http probe fails on 500`() = runBlocking {
        val port = serveOnce("500 Internal Server Error")
        assertFalse(SocketHealthProbe().check(HealthSpec(type = HealthType.HTTP, timeoutSeconds = 2), port))
    }

    /**
     * Serves one response whose body is written *after* a short delay, recording whether that write
     * threw. A probe that hangs up right after the status line (the old bug) would make the delayed
     * write fail with a reset/broken pipe; a probe that drains the response lets it succeed.
     */
    private data class DelayedServer(val port: Int, val writeError: AtomicReference<Throwable?>, val done: CountDownLatch)

    private fun serveDelayedBody(withContentLength: Boolean, bodySize: Int = 4096): DelayedServer {
        val server = ServerSocket(0)
        val writeError = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(1)
        thread(isDaemon = true) {
            server.use { s ->
                s.accept().use { client ->
                    val input = client.getInputStream().bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    try {
                        val out = client.getOutputStream()
                        val body = "x".repeat(bodySize).toByteArray()
                        val headers = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            if (withContentLength) append("Content-Length: ${body.size}\r\n")
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(headers.toByteArray())
                        out.flush()
                        Thread.sleep(60) // a probe that closed early would already be gone
                        out.write(body)
                        out.flush()
                    } catch (t: Throwable) {
                        writeError.set(t)
                    } finally {
                        done.countDown()
                    }
                }
            }
        }
        return DelayedServer(server.localPort, writeError, done)
    }

    @Test
    fun `http probe drains content-length body so the server write never resets`() = runBlocking {
        val srv = serveDelayedBody(withContentLength = true)
        val ok = SocketHealthProbe().check(
            HealthSpec(type = HealthType.HTTP, path = "/healthz", timeoutSeconds = 2), srv.port)
        assertTrue(ok)
        assertTrue("server thread should finish", srv.done.await(3, TimeUnit.SECONDS))
        assertNull("server should finish writing the body without a reset", srv.writeError.get())
    }

    @Test
    fun `http probe drains until close when length is unknown`() = runBlocking {
        val srv = serveDelayedBody(withContentLength = false)
        val ok = SocketHealthProbe().check(
            HealthSpec(type = HealthType.HTTP, path = "/healthz", timeoutSeconds = 2), srv.port)
        assertTrue(ok)
        assertTrue("server thread should finish", srv.done.await(3, TimeUnit.SECONDS))
        assertNull("server should finish writing the body without a reset", srv.writeError.get())
    }

    @Test
    fun `tcp probe fails when nothing listens`() = runBlocking {
        val port = ServerSocket(0).use { it.localPort } // closed again immediately
        assertFalse(SocketHealthProbe().check(HealthSpec(type = HealthType.TCP, timeoutSeconds = 1), port))
    }

    @Test
    fun `status line parsing`() {
        assertEquals(204, SocketHealthProbe.parseStatus("HTTP/1.1 204 No Content"))
        assertEquals(-1, SocketHealthProbe.parseStatus("garbage"))
    }

    @Test
    fun `log classifier recognises levels`() {
        assertEquals(LogLevel.ERROR, LogClassifier.classify(OutputLine.Stream.STDOUT, "ERROR:root:boom"))
        assertEquals(LogLevel.WARN, LogClassifier.classify(OutputLine.Stream.STDOUT, "WARNING something"))
        assertEquals(LogLevel.DEBUG, LogClassifier.classify(OutputLine.Stream.STDOUT, "[DEBUG] details"))
        assertEquals(LogLevel.INFO, LogClassifier.classify(OutputLine.Stream.STDOUT, "hello"))
        assertEquals(LogLevel.WARN, LogClassifier.classify(OutputLine.Stream.STDERR, "a note"))
        assertEquals(LogLevel.ERROR, LogClassifier.classify(OutputLine.Stream.STDERR, "Traceback (most recent call last):"))
        assertEquals(LogLevel.ERROR, LogClassifier.classify(OutputLine.Stream.STDOUT, """{"level":"error","msg":"x"}"""))
    }

    @Test
    fun `log classifier truncates runaway lines`() {
        val long = "x".repeat(LogClassifier.MAX_LINE_CHARS + 100)
        val t = LogClassifier.truncate(long)
        assertTrue(t.length < long.length)
        assertTrue(t.contains("truncated"))
    }
}
