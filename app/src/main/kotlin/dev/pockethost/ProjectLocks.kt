package dev.pockethost

import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap

/**
 * One lock per project for operations that stop a workload and change its code or data: deploys
 * (with their migration and rollback), data imports, undoing an import and restoring data. They
 * must never interleave, because each stops and restarts the workload around its change.
 *
 * Callers do not queue: if the project is busy, [tryRun] returns null at once so the UI can say so,
 * instead of an import silently waiting behind a deploy that is waiting for a health check.
 */
class ProjectLocks {
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val holders = ConcurrentHashMap<String, String>()

    /** Runs [block] holding the project's lock, or returns null if another operation holds it. */
    suspend fun <T> tryRun(projectId: String, what: String, block: suspend () -> T): T? {
        val m = locks.getOrPut(projectId) { Mutex() }
        if (!m.tryLock()) return null
        holders[projectId] = what
        try {
            return block()
        } finally {
            holders.remove(projectId)
            m.unlock()
        }
    }

    /** What currently holds the project's lock, for messages ("a deploy is in progress"). */
    fun holder(projectId: String): String? = holders[projectId]
}
