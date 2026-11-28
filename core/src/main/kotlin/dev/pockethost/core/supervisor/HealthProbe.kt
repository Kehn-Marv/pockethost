package dev.pockethost.core.supervisor

import dev.pockethost.core.manifest.HealthSpec
import dev.pockethost.core.manifest.HealthType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Checks whether a workload is healthy.
 */
fun interface HealthProbe {
    suspend fun check(spec: HealthSpec, port: Int): Boolean
}

/**
 * Real probe over raw loopback sockets.
 *
 * It deliberately avoids platform HTTP stacks: a raw socket is not subject to Android's cleartext
 * policy, has no connection pooling to confuse results, and lets us bound every phase with the
 * manifest's timeout. HTTP checks pass on any 2xx or 3xx status.
 *
 * The probe is a **well-behaved HTTP/1.1 client**. The status line alone decides health, but the
 * probe then **consumes the rest of the response** before it closes the socket. This matters for
 * every workload, not just one app: the probe sends `Connection: close`, so a conformant server
 * writes its whole response and then closes. If the probe hung up right after the status line, the
 * unread body left in the socket would make the close a TCP reset, and the server's still-pending
 * write would fail with `Connection reset by peer` / `Broken pipe` — harmless to the health verdict
 * but a confusing error in the workload's own logs on every single probe. Draining the response
 * lets the server finish writing first, so the teardown is clean and the workload stays quiet.
 *
 * Consumption is strictly bounded so a large, slow or misbehaving response can never make a probe
 * outlast its budget: it honors `Content-Length` when present (reading exactly the body, so a
 * keep-alive server is not waited on), otherwise reads until EOF, and in all cases stops at
 * [MAX_DRAIN_BYTES] or when the per-check deadline passes. Nothing in this phase can change the
 * health verdict, which is fixed from the status line.
 */
class SocketHealthProbe(private val host: String = "127.0.0.1") : HealthProbe {

    override suspend fun check(spec: HealthSpec, port: Int): Boolean = withContext(Dispatchers.IO) {
        val timeoutMs = (spec.timeoutSeconds * 1000).coerceAtLeast(MIN_TIMEOUT_MS)
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                when (spec.type) {
                    HealthType.NONE, HealthType.TCP -> true
                    HealthType.HTTP -> httpCheck(socket, spec, port, timeoutMs)
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun httpCheck(socket: Socket, spec: HealthSpec, port: Int, timeoutMs: Int): Boolean {
        val path = if (spec.path.startsWith("/")) spec.path else "/${spec.path}"
        val request = "GET $path HTTP/1.1\r\nHost: $host:$port\r\n" +
            "User-Agent: PocketHost-Health/1\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(request.toByteArray(Charsets.US_ASCII))
            flush()
        }

        val input = socket.getInputStream()
        val statusLine = readLine(input) ?: return false
        val healthy = parseStatus(statusLine) in 200..399

        // Courtesy drain. The verdict is already fixed; this only lets the workload's server finish
        // writing so it never sees a reset. Every failure here is swallowed on purpose.
        consumeResponse(input, timeoutMs)
        return healthy
    }

    /**
     * Reads and discards the remaining headers and body so the connection can close cleanly.
     * Bounded by a deadline derived from the check timeout and by [MAX_DRAIN_BYTES].
     */
    private fun consumeResponse(input: InputStream, timeoutMs: Int) {
        try {
            val deadline = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
            var contentLength = -1L
            var headerLines = 0
            while (headerLines < MAX_HEADER_LINES && System.nanoTime() < deadline) {
                val line = readLine(input) ?: return // EOF reached while reading headers
                headerLines++
                if (line.isEmpty()) break // blank line terminates the header section
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                    contentLength = line.substring(colon + 1).trim().toLongOrNull() ?: -1L
                }
            }
            drainBody(input, contentLength, deadline)
        } catch (_: Exception) {
            // Timed out, reset or closed: the health result does not depend on any of this.
        }
    }

    private fun drainBody(input: InputStream, contentLength: Long, deadline: Long) {
        val buffer = ByteArray(4096)
        if (contentLength in 0..MAX_DRAIN_BYTES.toLong()) {
            // Known length: read exactly the body and stop, so a keep-alive server is never waited on.
            var remaining = contentLength
            while (remaining > 0 && System.nanoTime() < deadline) {
                val want = minOf(buffer.size.toLong(), remaining).toInt()
                val n = input.read(buffer, 0, want)
                if (n == -1) break
                remaining -= n
            }
        } else {
            // Unknown or oversized length: read until the server closes, capped.
            var total = 0
            while (total < MAX_DRAIN_BYTES && System.nanoTime() < deadline) {
                val n = input.read(buffer)
                if (n == -1) break
                total += n
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < MAX_LINE_CHARS) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    companion object {
        private const val MIN_TIMEOUT_MS = 250
        private const val MAX_LINE_CHARS = 1024
        private const val MAX_HEADER_LINES = 100
        private const val MAX_DRAIN_BYTES = 64 * 1024

        /** Parses `HTTP/1.1 200 OK` into 200, or -1 if malformed. */
        fun parseStatus(line: String): Int {
            val parts = line.trim().split(' ')
            if (parts.size < 2 || !parts[0].startsWith("HTTP/")) return -1
            return parts[1].toIntOrNull() ?: -1
        }
    }
}
