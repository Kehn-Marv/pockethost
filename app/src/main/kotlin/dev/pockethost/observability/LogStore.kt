package dev.pockethost.observability

import android.util.Log
import dev.pockethost.core.log.LogEntry
import dev.pockethost.core.log.LogRingBuffer
import dev.pockethost.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Per-project structured logs.
 *
 * Writes land in a bounded in-memory ring buffer (for the live view) and a pending queue that is
 * flushed to the encrypted database in batched transactions twice a second. Durable storage is
 * bounded too: each project keeps its newest [maxStoredPerProject] lines. Lines are already
 * redacted by the supervisor before they reach this class.
 */
class LogStore(
    private val store: Store,
    scope: CoroutineScope,
    private val maxStoredPerProject: Int = 5_000,
    ringCapacity: Int = 2_000,
) {
    private data class Pending(val projectId: String, val deploymentId: String?, val entry: LogEntry)

    private val ringCapacity = ringCapacity
    private val buffers = ConcurrentHashMap<String, LogRingBuffer>()
    private val versions = ConcurrentHashMap<String, MutableStateFlow<Long>>()
    private val pending = ConcurrentLinkedQueue<Pending>()
    private val writesSincePrune = ConcurrentHashMap<String, Int>()

    init {
        scope.launch {
            while (isActive) {
                delay(500)
                flush()
            }
        }
    }

    fun append(projectId: String, deploymentId: String?, entry: LogEntry) {
        buffer(projectId).add(entry)
        pending.add(Pending(projectId, deploymentId, entry))
        version(projectId).value = version(projectId).value + 1
    }

    /** Recent lines for the live view, loading from durable storage after a process restart. */
    fun recent(projectId: String): List<LogEntry> {
        val buf = buffer(projectId)
        if (buf.size() == 0) {
            runCatching {
                store.logs(projectId, limit = ringCapacity).forEach {
                    buf.add(LogEntry(it.at, it.level, it.source, it.message))
                }
            }
        }
        return buf.snapshot()
    }

    /** Increments whenever new lines arrive for [projectId]. */
    fun changes(projectId: String): StateFlow<Long> = version(projectId)

    fun clear(projectId: String) {
        buffer(projectId).clear()
        runCatching { store.clearLogs(projectId) }
        version(projectId).value = version(projectId).value + 1
    }

    @Synchronized
    fun flush() {
        if (pending.isEmpty()) return
        val batch = ArrayList<Pending>(pending.size)
        while (true) batch += pending.poll() ?: break
        val grouped = batch.groupBy { it.projectId to it.deploymentId }
        for ((key, items) in grouped) {
            val (projectId, deploymentId) = key
            try {
                store.insertLogs(projectId, deploymentId, items.map { it.entry })
                val n = (writesSincePrune[projectId] ?: 0) + items.size
                if (n >= 500) {
                    store.pruneLogs(projectId, maxStoredPerProject)
                    writesSincePrune[projectId] = 0
                } else {
                    writesSincePrune[projectId] = n
                }
            } catch (t: Throwable) {
                // A project deleted mid-flush, or a full disk. Logs are best-effort; never crash.
                Log.w("PocketHost/Logs", "could not persist ${items.size} log lines", t)
            }
        }
    }

    private fun buffer(projectId: String) = buffers.getOrPut(projectId) { LogRingBuffer(ringCapacity) }
    private fun version(projectId: String) = versions.getOrPut(projectId) { MutableStateFlow(0L) }
}
