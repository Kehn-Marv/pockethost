package dev.pockethost.core.log

enum class LogLevel { DEBUG, INFO, WARN, ERROR }

enum class LogSource { SYSTEM, RUNTIME, STDOUT, STDERR, DEPLOY, NETWORK }

/**
 * One structured log entry. [message] is already redacted before it reaches here.
 */
data class LogEntry(
    val epochMillis: Long,
    val level: LogLevel,
    val source: LogSource,
    val message: String,
)

/**
 * A fixed-capacity in-memory ring buffer of recent log entries per workload.
 *
 * This backs the live log view. It never grows without bound (the oldest entry is dropped when
 * full) so a chatty workload cannot exhaust memory. Durable logs are written separately to disk
 * with size-based rotation (see [LogRotation]).
 */
class LogRingBuffer(val capacity: Int = 2_000) {
    init {
        require(capacity > 0)
    }

    private val entries = ArrayDeque<LogEntry>(capacity)

    @Synchronized
    fun add(entry: LogEntry) {
        if (entries.size >= capacity) entries.removeFirst()
        entries.addLast(entry)
    }

    @Synchronized
    fun snapshot(level: LogLevel? = null, source: LogSource? = null): List<LogEntry> =
        entries.filter { (level == null || it.level.ordinal >= level.ordinal) && (source == null || it.source == source) }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() = entries.clear()
}

/**
 * Pure policy for rotating on-disk log segments. Given the current segment sizes (oldest first) and
 * a total budget, returns how many of the oldest segments to delete to get back under budget. This
 * keeps durable logs bounded without ever touching the newest, in-progress segment.
 */
object LogRotation {
    /**
     * @param segmentSizes byte sizes of closed segments, oldest first.
     * @param maxTotalBytes budget across all segments.
     * @return number of oldest segments to delete.
     */
    fun segmentsToDelete(segmentSizes: List<Long>, maxTotalBytes: Long): Int {
        require(maxTotalBytes >= 0)
        var total = segmentSizes.sum()
        var deleted = 0
        var i = 0
        while (total > maxTotalBytes && i < segmentSizes.size) {
            total -= segmentSizes[i]
            i++
            deleted++
        }
        return deleted
    }
}
