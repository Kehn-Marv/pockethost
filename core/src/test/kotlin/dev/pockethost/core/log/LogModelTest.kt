package dev.pockethost.core.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogModelTest {

    private fun entry(level: LogLevel, source: LogSource = LogSource.STDOUT, msg: String = "m") =
        LogEntry(epochMillis = 0, level = level, source = source, message = msg)

    @Test
    fun `ring buffer drops oldest beyond capacity`() {
        val buf = LogRingBuffer(capacity = 3)
        repeat(5) { buf.add(entry(LogLevel.INFO, msg = "line$it")) }
        assertEquals(3, buf.size())
        val msgs = buf.snapshot().map { it.message }
        assertEquals(listOf("line2", "line3", "line4"), msgs)
    }

    @Test
    fun `snapshot filters by level`() {
        val buf = LogRingBuffer()
        buf.add(entry(LogLevel.DEBUG))
        buf.add(entry(LogLevel.INFO))
        buf.add(entry(LogLevel.ERROR))
        val warnsAndUp = buf.snapshot(level = LogLevel.WARN)
        assertEquals(1, warnsAndUp.size)
        assertEquals(LogLevel.ERROR, warnsAndUp.first().level)
    }

    @Test
    fun `snapshot filters by source`() {
        val buf = LogRingBuffer()
        buf.add(entry(LogLevel.INFO, LogSource.STDOUT))
        buf.add(entry(LogLevel.INFO, LogSource.STDERR))
        assertEquals(1, buf.snapshot(source = LogSource.STDERR).size)
    }

    @Test
    fun `rotation deletes oldest segments until under budget`() {
        // Oldest-first sizes; budget 100.
        val sizes = listOf(40L, 40L, 40L, 40L) // total 160
        // Need to drop enough to get <= 100: drop 40 -> 120, drop 40 -> 80. So 2 segments.
        assertEquals(2, LogRotation.segmentsToDelete(sizes, maxTotalBytes = 100))
    }

    @Test
    fun `rotation keeps everything when under budget`() {
        assertEquals(0, LogRotation.segmentsToDelete(listOf(10L, 10L), maxTotalBytes = 100))
    }

    @Test
    fun `rotation never reports more than available`() {
        val n = LogRotation.segmentsToDelete(listOf(100L, 100L), maxTotalBytes = 0)
        assertTrue(n <= 2)
        assertEquals(2, n)
    }
}
