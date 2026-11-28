package dev.pockethost.core.gateway

import java.io.InputStream

/**
 * A parsed HTTP/1.x request head. Only the head is parsed; the body is streamed through untouched,
 * so the proxy works for any body framing (Content-Length, chunked) and for WebSocket upgrades.
 */
class HttpHead(
    val method: String,
    val target: String,
    val version: String,
    /** Header names in their original case, in order. Duplicates are preserved. */
    val headers: List<Pair<String, String>>,
) {
    fun header(name: String): String? = headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    fun has(name: String): Boolean = headers.any { it.first.equals(name, ignoreCase = true) }

    val isUpgrade: Boolean
        get() = header("Upgrade") != null &&
            header("Connection")?.split(',')?.any { it.trim().equals("upgrade", ignoreCase = true) } == true

    val path: String get() = target.substringBefore('?')

    fun withTarget(newTarget: String) = HttpHead(method, newTarget, version, headers)

    fun encode(extra: List<Pair<String, String>> = emptyList(), drop: (String) -> Boolean = { false }): ByteArray {
        val sb = StringBuilder()
        sb.append(method).append(' ').append(target).append(' ').append(version).append("\r\n")
        for ((k, v) in headers) if (!drop(k)) sb.append(k).append(": ").append(v).append("\r\n")
        for ((k, v) in extra) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        return sb.toString().toByteArray(Charsets.ISO_8859_1)
    }

    companion object {
        const val MAX_HEAD_BYTES = 32 * 1024
        const val MAX_HEADERS = 100

        class Malformed(message: String) : Exception(message)

        /**
         * Reads bytes up to and including the blank line ending the head. Returns the parsed head and
         * any bytes read past it (the start of the body). Returns null on a clean EOF before any byte.
         */
        fun read(input: InputStream): Pair<HttpHead, ByteArray>? {
            val buf = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            var headEnd = -1
            while (headEnd < 0) {
                val n = input.read(chunk)
                if (n == -1) {
                    if (buf.size() == 0) return null
                    throw Malformed("connection closed in the middle of the request head")
                }
                buf.write(chunk, 0, n)
                if (buf.size() > MAX_HEAD_BYTES + chunk.size) throw Malformed("request head too large")
                headEnd = indexOfHeadEnd(buf.toByteArray())
                if (headEnd < 0 && buf.size() > MAX_HEAD_BYTES) throw Malformed("request head too large")
            }
            val all = buf.toByteArray()
            val headText = String(all, 0, headEnd, Charsets.ISO_8859_1)
            val rest = all.copyOfRange(headEnd + 4, all.size)
            return parse(headText) to rest
        }

        fun parse(text: String): HttpHead {
            val lines = text.split("\r\n")
            val requestLine = lines.firstOrNull() ?: throw Malformed("empty request")
            val parts = requestLine.split(' ')
            if (parts.size != 3) throw Malformed("bad request line")
            val (method, target, version) = parts
            if (!METHOD.matches(method)) throw Malformed("bad method")
            if (!version.startsWith("HTTP/1.")) throw Malformed("unsupported protocol $version")
            if (target.isEmpty() || target.any { it.code < 0x21 || it.code > 0x7e }) throw Malformed("bad request target")
            val headers = ArrayList<Pair<String, String>>()
            for (line in lines.drop(1)) {
                if (line.isEmpty()) continue
                val idx = line.indexOf(':')
                if (idx <= 0) throw Malformed("bad header line")
                val name = line.substring(0, idx)
                if (!TOKEN.matches(name)) throw Malformed("bad header name")
                val value = line.substring(idx + 1).trim()
                if (value.any { it == '\r' || it == '\n' }) throw Malformed("bad header value")
                headers += name to value
                if (headers.size > MAX_HEADERS) throw Malformed("too many headers")
            }
            // Request smuggling defence: refuse ambiguous body framing outright.
            val te = headers.filter { it.first.equals("Transfer-Encoding", true) }
            val cl = headers.filter { it.first.equals("Content-Length", true) }
            if (te.isNotEmpty() && cl.isNotEmpty()) throw Malformed("both Content-Length and Transfer-Encoding")
            if (cl.map { it.second }.distinct().size > 1) throw Malformed("conflicting Content-Length")
            if (cl.isNotEmpty() && cl.first().second.toLongOrNull()?.let { it < 0 } != false) throw Malformed("bad Content-Length")
            return HttpHead(method, target, version, headers)
        }

        private fun indexOfHeadEnd(b: ByteArray): Int {
            for (i in 0..b.size - 4) {
                if (b[i] == '\r'.code.toByte() && b[i + 1] == '\n'.code.toByte() && b[i + 2] == '\r'.code.toByte() && b[i + 3] == '\n'.code.toByte()) return i
            }
            return -1
        }

        private val METHOD = Regex("^[A-Z]{3,10}$")
        private val TOKEN = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")
    }
}
