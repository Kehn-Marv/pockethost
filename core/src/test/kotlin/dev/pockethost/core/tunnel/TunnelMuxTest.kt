package dev.pockethost.core.tunnel

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/** Two muxes joined back-to-back through queues, standing in for the WebSocket. */
class TunnelMuxTest {

    private class Link {
        val toPhone = LinkedBlockingQueue<ByteArray>()
        val toRelay = LinkedBlockingQueue<ByteArray>()
        @Volatile var up = true
    }

    private fun pair(onOpen: (TunnelStream, String) -> Unit, window: Int = 64 * 1024): Pair<TunnelMux, TunnelMux> {
        val link = Link()
        val relay = TunnelMux(sendRaw = { link.up && link.toPhone.offer(it) }, window = window)
        val phone = TunnelMux(sendRaw = { link.up && link.toRelay.offer(it) }, onOpen = onOpen, window = window)
        thread(isDaemon = true) { while (true) { val m = link.toPhone.poll(5, TimeUnit.SECONDS) ?: break; phone.receive(m) } }
        thread(isDaemon = true) { while (true) { val m = link.toRelay.poll(5, TimeUnit.SECONDS) ?: break; relay.receive(m) } }
        return relay to phone
    }

    @Test
    fun `frame codec round trips`() {
        val f = FrameCodec.decode(FrameCodec.encode(FrameType.DATA, 7, byteArrayOf(1, 2, 3)))
        assertEquals(FrameType.DATA, f.type)
        assertEquals(7, f.stream)
        assertArrayEquals(byteArrayOf(1, 2, 3), f.payload)
    }

    @Test(expected = TunnelProtocolException::class)
    fun `truncated frame is rejected`() {
        FrameCodec.decode(byteArrayOf(1, 0))
    }

    @Test
    fun `echo over a stream with more data than the window`() {
        val (relay, _) = pair({ s, _ ->
            thread(isDaemon = true) {
                val buf = ByteArray(8192)
                while (true) {
                    val n = s.input.read(buf)
                    if (n == -1) break
                    s.output.write(buf, 0, n)
                }
                s.output.close()
            }
        }, window = 16 * 1024)
        val stream = relay.open("""{"service":"echo"}""")
        val data = Random(3).nextBytes(300_000)
        val writer = thread(isDaemon = true) {
            stream.output.write(data)
            stream.output.close()
        }
        val got = stream.input.readBytes()
        writer.join(10_000)
        assertArrayEquals(data, got)
    }

    @Test
    fun `reset propagates to the reader`() {
        val (relay, _) = pair({ s, _ -> s.abort("handler refused") })
        val stream = relay.open("{}")
        val error = runCatching { stream.input.read() }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(error!!.message!!.contains("handler refused"))
    }

    @Test
    fun `closing the session fails every open stream`() {
        val (relay, _) = pair({ _, _ -> })
        val a = relay.open("{}")
        val b = relay.open("{}")
        relay.closeAll("connection lost")
        assertTrue(runCatching { a.input.read() }.exceptionOrNull() is IOException)
        assertTrue(runCatching { b.input.read() }.exceptionOrNull() is IOException)
    }

    @Test(expected = TunnelProtocolException::class)
    fun `peer exceeding the flow control window is a protocol error`() {
        val mux = TunnelMux(sendRaw = { true }, onOpen = { _, _ -> }, window = 10)
        mux.receive(FrameCodec.encode(FrameType.OPEN, 1, "{}".toByteArray()))
        mux.receive(FrameCodec.encode(FrameType.DATA, 1, ByteArray(11)))
    }
}
