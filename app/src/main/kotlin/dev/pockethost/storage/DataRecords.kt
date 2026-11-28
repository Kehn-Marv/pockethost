package dev.pockethost.storage

import dev.pockethost.data.Store
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Small per-project records about data changes, kept in the settings table: the last data import
 * (so it can be undone) and an offer to restore data after a deploy was rolled back.
 */
class DataRecords(private val store: Store) {

    @Serializable
    data class ImportRecord(
        val volume: String,
        /** Snapshot of the volume taken just before the import; restoring it undoes the import. */
        val snapshotId: String,
        val at: Long,
        val files: Int,
        val bytes: Long,
        val mode: String,
        val source: String,
    )

    @Serializable
    data class RestoreOffer(
        /** Snapshot of all volumes taken before the failed deploy. */
        val snapshotId: String,
        val failedVersion: Int,
        val activeVersion: Int?,
        val at: Long,
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun lastImport(projectId: String): ImportRecord? = read(IMPORT + projectId, ImportRecord.serializer())
    fun saveImport(projectId: String, r: ImportRecord) = store.putSetting(IMPORT + projectId, json.encodeToString(ImportRecord.serializer(), r))
    fun clearImport(projectId: String) = store.putSetting(IMPORT + projectId, "")

    fun restoreOffer(projectId: String): RestoreOffer? = read(OFFER + projectId, RestoreOffer.serializer())
    fun saveRestoreOffer(projectId: String, r: RestoreOffer) = store.putSetting(OFFER + projectId, json.encodeToString(RestoreOffer.serializer(), r))
    fun clearRestoreOffer(projectId: String) = store.putSetting(OFFER + projectId, "")

    private fun <T> read(key: String, serializer: kotlinx.serialization.KSerializer<T>): T? =
        store.setting(key)?.takeIf { it.isNotBlank() }?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() }

    companion object {
        private const val IMPORT = "data.lastImport."
        private const val OFFER = "data.restoreOffer."
    }
}
