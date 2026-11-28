package dev.pockethost.relay

import dev.pockethost.core.gateway.HttpHead
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64

/**
 * Server side of RFC 6455, limited to what the relay needs: binary messages, ping/pong and close.
 *
 * Kept deliberately small because it faces the internet. It enforces the RFC's client rules (frames
 * must be masked, reserved bits clear, control frames short and unfragmented) and a hard message
 * size cap, and fails closed on anything unexpected.
 */
class WsConnection(private val socket: Socket, private val maxMessageBytes: Int = 256 * 1024) {
    private val input = DataInputStream(socket.getInputStream().buffered())
    private val output: OutputStream = socket.getOutputStream()
    private val writeLock = java.util.concurrent.locks.ReentrantLock()
    @Volatile var closed = false
        private set

    /** Last time any frame arrived; used for liveness checks. */
    @Volatile var lastSeen: Long = System.currentTimeMillis()
        private set

    /** Reads the next binary message, answering pings transparently. Returns null when the peer closes. */
    fun readMessage(): ByteArray? {
        val message = java.io.ByteArrayOutputStream()
        var inFragmented = false
        while (true) {
            val b0 = try { input.readUnsignedByte() } catch (_: EOFException) { return null }
            val b1 = input.readUnsignedByte()
            lastSeen = System.currentTimeMillis()
            val fin = b0 and 0x80 != 0
            if (b0 and 0x70 != 0) throw IOException("reserved bits set")
            val opcode = b0 and 0x0F
            val masked = b1 and 0x80 != 0
            if (!masked) throw IOException("client frames must be masked")
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) len = input.readUnsignedShort().toLong()
            else if (len == 127L) len = input.readLong()
            if (len < 0 || len > maxMessageBytes) throw IOException("frame too large")
            val mask = ByteArray(4).also { input.readFully(it) }
            val payload = ByteArray(len.toInt()).also { input.readFully(it) }
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            if (opcode >= 0x8 && (!fin || payload.size > 125)) throw IOException("control frames must be short and unfragmented")

            when (opcode) {
                0x8 -> { // close
                    sendFrame(0x8, payload.copyOf(minOf(payload.size, 125)))
                    closed = true
                    return null
                }
                0x9 -> sendFrame(0xA, payload) // ping
                0xA -> Unit // pong
                0x2, 0x1 -> {
                    if (inFragmented) throw IOException("new data frame inside a fragmented message")
                    if (opcode == 0x1) throw IOException("text messages are not part of the protocol")
                    message.write(payload)
                    if (fin) return message.toByteArray()
                    inFragmented = true
                }
                0x0 -> {
                    if (!inFragmented) throw IOException("continuation without a start frame")
                    message.write(payload)
                    if (message.size() > maxMessageBytes) throw IOException("message too large")
                    if (fin) return message.toByteArray()
                }
                else -> throw IOException("unknown opcode $opcode")
            }
        }
    }

    fun sendBinary(bytes: ByteArray): Boolean = sendFrame(0x2, bytes)

    /** Skipped (returns false) while another write is in progress; that write proves liveness. */
    fun ping(): Boolean = sendFrame(0x9, ByteArray(0), waitMillis = 0)

    /**
     * Sends a close frame if the connection still accepts writes, then always closes the socket.
     * A peer that stopped reading cannot block this for more than a couple of seconds: if the
     * write lock stays busy, the socket is closed without the frame, which also unblocks the writer.
     */
    fun close(code: Int = 1000, reason: String = "") {
        if (!closed) {
            val r = reason.toByteArray().copyOf(minOf(reason.length, 120))
            val p = byteArrayOf((code shr 8).toByte(), code.toByte()) + r
            sendFrame(0x8, p, waitMillis = 2_000)
            closed = true
        }
        runCatching { socket.close() }
    }

    /** Server frames are never masked. [waitMillis] < 0 waits for the write lock indefinitely. */
    private fun sendFrame(opcode: Int, payload: ByteArray, waitMillis: Long = -1): Boolean {
        val locked = if (waitMillis < 0) {
            writeLock.lock()
            true
        } else {
            writeLock.tryLock(waitMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        if (!locked) return false
        try {
            return writeFrameLocked(opcode, payload)
        } finally {
            writeLock.unlock()
        }
    }

    private fun writeFrameLocked(opcode: Int, payload: ByteArray): Boolean {
        if (closed && opcode != 0x8) return false
        return try {
            val header = java.io.ByteArrayOutputStream(10)
            header.write(0x80 or opcode)
            when {
                payload.size < 126 -> header.write(payload.size)
                payload.size <= 0xFFFF -> { header.write(126); header.write(payload.size shr 8); header.write(payload.size and 0xFF) }
                else -> { header.write(127); for (i in 7 downTo 0) header.write(((payload.size.toLong() shr (8 * i)) and 0xFF).toInt()) }
            }
            output.write(header.toByteArray())
            output.write(payload)
            output.flush()
            true
        } catch (_: IOException) {
            closed = true
            false
        }
    }

    companion object {
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        /** Validates an upgrade request and writes the 101 response. Returns false if it is not a valid upgrade. */
        fun accept(head: HttpHead, out: OutputStream): Boolean {
            val key = head.header("Sec-WebSocket-Key") ?: return false
            if (!head.isUpgrade || !head.header("Upgrade").equals("websocket", ignoreCase = true)) return false
            if (head.header("Sec-WebSocket-Version") != "13") return false
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key.trim() + GUID).toByteArray()))
            out.write(
                ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
            )
            out.flush()
            return true
        }
    }
}
