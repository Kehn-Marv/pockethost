package dev.pockethost.observability

import android.util.Log
import dev.pockethost.core.log.LogLevel
import dev.pockethost.data.EventRecord
import dev.pockethost.data.Store
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Durable, user-visible activity timeline: deployments, restarts, crashes, hosting changes,
 * connectivity changes and job failures. Messages must never contain secret values; callers pass
 * descriptions, not payloads.
 */
class EventLog(private val store: Store) {

    private val _version = MutableStateFlow(0L)

    /** Increments on every new event so screens know to refresh. */
    val version: StateFlow<Long> = _version.asStateFlow()

    fun record(projectId: String?, level: LogLevel, kind: String, message: String) {
        try {
            store.addEvent(projectId, System.currentTimeMillis(), level, kind, message)
            if (_version.value % 200 == 0L) store.pruneEvents(keep = 5_000)
        } catch (t: Throwable) {
            Log.w(TAG, "could not persist event $kind", t)
        }
        when (level) {
            LogLevel.ERROR -> Log.e(TAG, "[$kind] $message")
            LogLevel.WARN -> Log.w(TAG, "[$kind] $message")
            else -> Log.i(TAG, "[$kind] $message")
        }
        _version.value = _version.value + 1
    }

    fun info(projectId: String?, kind: String, message: String) = record(projectId, LogLevel.INFO, kind, message)
    fun warn(projectId: String?, kind: String, message: String) = record(projectId, LogLevel.WARN, kind, message)
    fun error(projectId: String?, kind: String, message: String) = record(projectId, LogLevel.ERROR, kind, message)

    fun recent(limit: Int = 200, projectId: String? = null): List<EventRecord> = store.events(limit, projectId)

    companion object {
        private const val TAG = "PocketHost/Event"
    }
}
