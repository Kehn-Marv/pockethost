package dev.pockethost.core.tunnel

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * PocketHost relay tunnel protocol, version 1. Specified in docs/RELAY_PROTOCOL.md.
 *
 * Every WebSocket binary message carries exactly one frame:
 * ```
 * u8  type
 * u32 stream id (0 for session-level frames), big-endian
 * ... payload
 * ```
 */
object FrameType {
    const val HELLO = 0x01   // phone -> relay, JSON
    const val READY = 0x02   // relay -> phone, JSON
    const val OPEN = 0x10    // relay -> phone, JSON {"service","client"}
    const val DATA = 0x11    // both, raw bytes
    const val END = 0x12     // both, sender will write no more on this stream
    const val RESET = 0x13   // both, UTF-8 reason; stream is aborted
    const val WINDOW = 0x14  // both, u32 additional bytes the receiver accepts
    const val PING = 0x20    // both, 8-byte nonce
    const val PONG = 0x21    // both, echoes the nonce
    const val ERROR = 0x30   // relay -> phone, JSON {"code","message"}; session ends
}

class Frame(val type: Int, val stream: Int, val payload: ByteArray)

class TunnelProtocolException(message: String) : IOException(message)

object FrameCodec {
    const val HEADER = 5

    fun encode(type: Int, stream: Int, payload: ByteArray = EMPTY, offset: Int = 0, length: Int = payload.size): ByteArray {
        val out = ByteArray(HEADER + length)
        out[0] = type.toByte()
        ByteBuffer.wrap(out, 1, 4).putInt(stream)
        System.arraycopy(payload, offset, out, HEADER, length)
        return out
    }

    fun decode(bytes: ByteArray): Frame {
        if (bytes.size < HEADER) throw TunnelProtocolException("frame shorter than its header")
        val type = bytes[0].toInt() and 0xFF
        val stream = ByteBuffer.wrap(bytes, 1, 4).int
        return Frame(type, stream, bytes.copyOfRange(HEADER, bytes.size))
    }

    fun u32(v: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array()
    fun readU32(b: ByteArray): Int = if (b.size >= 4) ByteBuffer.wrap(b).int else throw TunnelProtocolException("short u32")

    val EMPTY = ByteArray(0)
}

/**
 * One bidirectional byte stream inside a tunnel session, exposed as ordinary blocking
 * [InputStream]/[OutputStream] so existing proxy code can run over it unchanged.
 *
 * Flow control is credit based: a sender may only have [window] unacknowledged bytes in flight;
 * the receiver returns credit (WINDOW) as the application consumes data. A slow consumer therefore
 * slows its producer instead of making either side buffer without bound.
 */
class TunnelStream internal constructor(
    val id: Int,
    private val mux: TunnelMux,
    private val window: Int,
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val inbound = ArrayDeque<ByteArray>()
    private var headOffset = 0
    private var buffered = 0
    private var remoteEnded = false
    private var reset: String? = null
    private var localEnded = false
    private var sendCredit = window
    private var consumedSinceGrant = 0

    val isClosed: Boolean get() = lock.withLock { reset != null || (remoteEnded && localEnded && inbound.isEmpty()) }

    val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            var grant = 0
            val n: Int
            lock.withLock {
                while (inbound.isEmpty() && !remoteEnded && reset == null) changed.await()
                reset?.let { throw IOException("stream reset: $it") }
                if (inbound.isEmpty()) return -1
                val headChunk = inbound.first()
                n = minOf(len, headChunk.size - headOffset)
                System.arraycopy(headChunk, headOffset, b, off, n)
                headOffset += n
                if (headOffset == headChunk.size) {
                    inbound.removeFirst()
                    headOffset = 0
                }
                buffered -= n
                consumedSinceGrant += n
                if (consumedSinceGrant >= window / 4 || (inbound.isEmpty() && consumedSinceGrant > 0)) {
                    grant = consumedSinceGrant
                    consumedSinceGrant = 0
                }
            }
            if (grant > 0 && !remoteEnded) mux.sendFrame(FrameType.WINDOW, id, FrameCodec.u32(grant))
            return n
        }

        override fun available(): Int = lock.withLock { buffered }

        override fun close() {
            // Closing the reader alone does not abort the stream; the writer side decides that.
        }
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var pos = off
            val end = off + len
            while (pos < end) {
                val n: Int
                lock.withLock {
                    while (sendCredit <= 0 && reset == null && !localEnded) {
                        if (!changed.await(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                            throw IOException("stream $id stalled: peer granted no credit for ${SEND_TIMEOUT_SECONDS}s")
                        }
                    }
                    reset?.let { throw IOException("stream reset: $it") }
                    if (localEnded) throw IOException("stream already closed")
                    n = minOf(end - pos, sendCredit, MAX_CHUNK)
                    sendCredit -= n
                }
                if (!mux.sendFrame(FrameType.DATA, id, b, pos, n)) {
                    abort("tunnel connection lost")
                    throw IOException("tunnel connection lost")
                }
                pos += n
            }
        }

        override fun close() {
            val send = lock.withLock {
                if (localEnded || reset != null) false else { localEnded = true; true }
            }
            if (send) mux.sendFrame(FrameType.END, id)
            mux.maybeRemove(this@TunnelStream)
        }
    }

    /** Aborts the stream locally and tells the peer. */
    fun abort(reason: String) {
        val first = lock.withLock {
            if (reset != null) false else { reset = reason; changed.signalAll(); true }
        }
        if (first) mux.sendFrame(FrameType.RESET, id, reason.toByteArray(Charsets.UTF_8))
        mux.remove(id)
    }

    internal fun onData(bytes: ByteArray) {
        lock.withLock {
            if (reset != null) return
            if (remoteEnded) throw TunnelProtocolException("DATA after END on stream $id")
            if (buffered + bytes.size > window) throw TunnelProtocolException("peer exceeded the flow-control window on stream $id")
            if (bytes.isEmpty()) return
            inbound.addLast(bytes)
            buffered += bytes.size
            changed.signalAll()
        }
    }

    internal fun onEnd() {
        lock.withLock {
            remoteEnded = true
            changed.signalAll()
        }
        mux.maybeRemove(this)
    }

    internal fun onReset(reason: String) {
        lock.withLock {
            if (reset == null) reset = reason
            changed.signalAll()
        }
        mux.remove(id)
    }

    internal fun onWindow(credit: Int) {
        if (credit <= 0) throw TunnelProtocolException("non-positive WINDOW credit")
        lock.withLock {
            sendCredit = (sendCredit.toLong() + credit).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            changed.signalAll()
        }
    }

    internal fun finishedBothWays(): Boolean = lock.withLock { reset != null || (remoteEnded && localEnded) }

    companion object {
        const val MAX_CHUNK = 32 * 1024
        const val SEND_TIMEOUT_SECONDS = 60L
    }
}

/**
 * Multiplexes [TunnelStream]s over one message-oriented connection (a WebSocket). Shared by the
 * phone and the relay; only who opens streams differs. [sendRaw] must be thread-safe and must not
 * block indefinitely; it returns false if the connection is gone.
 */
class TunnelMux(
    private val sendRaw: (ByteArray) -> Boolean,
    /** Called on the phone for each stream the relay opens. Must not block the caller. */
    private val onOpen: ((TunnelStream, String) -> Unit)? = null,
    /** Called for session-level frames (HELLO, READY, PING, PONG, ERROR). */
    private val onControl: (Frame) -> Unit = {},
    val window: Int = 128 * 1024,
    val maxStreams: Int = 64,
) {
    private val streams = ConcurrentHashMap<Int, TunnelStream>()
    private val nextId = AtomicInteger(1)
    @Volatile private var closed = false

    val openStreams: Int get() = streams.size

    fun sendFrame(type: Int, stream: Int, payload: ByteArray = FrameCodec.EMPTY, offset: Int = 0, length: Int = payload.size): Boolean {
        if (closed) return false
        return sendRaw(FrameCodec.encode(type, stream, payload, offset, length))
    }

    /** Relay side: opens a new stream to the phone. */
    fun open(infoJson: String): TunnelStream {
        if (closed) throw IOException("tunnel is closed")
        if (streams.size >= maxStreams) throw IOException("too many concurrent streams")
        val id = nextId.getAndIncrement()
        val s = TunnelStream(id, this, window)
        streams[id] = s
        if (!sendFrame(FrameType.OPEN, id, infoJson.toByteArray(Charsets.UTF_8))) {
            streams.remove(id)
            throw IOException("tunnel connection lost")
        }
        return s
    }

    /** Dispatches one received message. Protocol violations abort the whole session. */
    fun receive(bytes: ByteArray) {
        val f = FrameCodec.decode(bytes)
        if (f.stream == 0) {
            onControl(f)
            return
        }
        when (f.type) {
            FrameType.OPEN -> {
                val handler = onOpen ?: throw TunnelProtocolException("unexpected OPEN")
                if (streams.containsKey(f.stream)) throw TunnelProtocolException("duplicate stream ${f.stream}")
                if (streams.size >= maxStreams) {
                    sendFrame(FrameType.RESET, f.stream, "too many concurrent streams".toByteArray())
                    return
                }
                val s = TunnelStream(f.stream, this, window)
                streams[f.stream] = s
                handler(s, f.payload.toString(Charsets.UTF_8))
            }
            FrameType.DATA -> streams[f.stream]?.onData(f.payload)
            FrameType.END -> streams[f.stream]?.onEnd()
            FrameType.RESET -> streams[f.stream]?.onReset(f.payload.toString(Charsets.UTF_8).ifEmpty { "reset by peer" })
            FrameType.WINDOW -> streams[f.stream]?.onWindow(FrameCodec.readU32(f.payload))
            else -> throw TunnelProtocolException("unknown frame type ${f.type}")
        }
    }

    internal fun remove(id: Int) {
        streams.remove(id)
    }

    internal fun maybeRemove(s: TunnelStream) {
        if (s.finishedBothWays()) streams.remove(s.id)
    }

    /** Tears down every stream, e.g. when the WebSocket drops. */
    fun closeAll(reason: String) {
        closed = true
        val all = streams.values.toList()
        streams.clear()
        all.forEach { it.onReset(reason) }
    }
}
