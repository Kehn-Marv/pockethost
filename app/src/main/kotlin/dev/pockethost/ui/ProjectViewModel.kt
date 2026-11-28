package dev.pockethost.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.pockethost.PocketHostApp
import dev.pockethost.core.log.LogEntry
import dev.pockethost.core.manifest.Manifest
import dev.pockethost.core.manifest.ManifestParser
import dev.pockethost.core.supervisor.WorkloadSnapshot
import dev.pockethost.data.Deployment
import dev.pockethost.data.EnvVar
import dev.pockethost.data.Project
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Per-project screen state. Loaded on IO, refreshed when the project's workload or logs change. */
class ProjectViewModel(application: Application, val projectId: String) : AndroidViewModel(application) {

    private val graph = (application as PocketHostApp).graph

    data class State(
        val project: Project? = null,
        val snapshot: WorkloadSnapshot? = null,
        val deployments: List<Deployment> = emptyList(),
        val activeManifest: Manifest? = null,
        val sourceManifest: ManifestParser.Result? = null,
        val env: List<EnvVar> = emptyList(),
        val secrets: List<Pair<String, Long>> = emptyList(),
        val files: List<String> = emptyList(),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            refresh()
            _logs.value = graph.logs.recent(projectId)
        }
        viewModelScope.launch(Dispatchers.IO) {
            combine(graph.supervisor.snapshots, graph.events.version) { s, _ -> s[projectId] }
                .collect { refresh() }
        }
        @OptIn(FlowPreview::class)
        viewModelScope.launch(Dispatchers.IO) {
            // Live log tail: at most ~4 UI updates a second, however chatty the workload is.
            graph.logs.changes(projectId).sample(250).collect { _logs.value = graph.logs.recent(projectId) }
        }
    }

    fun refresh() {
        val p = graph.store.project(projectId)
        val active = p?.activeDeploymentId?.let { graph.deployments.get(it) }
        _state.value = State(
            project = p,
            snapshot = graph.supervisor.snapshot(projectId),
            deployments = graph.deployments.history(projectId),
            activeManifest = active?.let { graph.deployments.manifestOf(it) },
            sourceManifest = graph.projects.parseManifest(projectId),
            env = graph.projects.env(projectId),
            secrets = graph.projects.secretNames(projectId),
            files = graph.projects.listSourceFiles(projectId),
        )
    }

    fun setEnv(name: String, value: String) = io { graph.projects.setEnv(projectId, name.trim(), value); say("Saved $name. Restart to apply.") }
    fun deleteEnv(name: String) = io { graph.projects.deleteEnv(projectId, name); say("Removed $name") }
    fun setSecret(name: String, value: String) = io { graph.projects.setSecret(projectId, name.trim(), value); say("Secret $name saved. Restart to apply.") }
    fun deleteSecret(name: String) = io { graph.projects.deleteSecret(projectId, name); say("Secret $name deleted") }

    fun setAutoStart(on: Boolean) = io {
        graph.store.project(projectId)?.let { graph.projects.update(it.copy(autoStart = on)) }
    }

    fun createFile(path: String) = io {
        if (graph.projects.readSourceFile(projectId, path) == null) graph.projects.writeSourceFile(projectId, path, "")
    }

    fun deleteFile(path: String) = io { graph.projects.deleteSourceFile(projectId, path); say("Deleted $path") }

    fun clearLogs() = io {
        graph.logs.clear(projectId)
        _logs.value = emptyList()
    }

    fun verifyActive() = io {
        val depId = graph.store.project(projectId)?.activeDeploymentId ?: return@io say("Nothing deployed yet")
        val problems = graph.deployments.verify(projectId, depId)
        say(if (problems.isEmpty()) "Integrity verified: every file matches its checksum" else "Integrity problems: " + problems.take(3).joinToString("; "))
    }

    fun logText(): String = _logs.value.joinToString("\n") { "${dev.pockethost.ui.components.Fmt.time(it.epochMillis)} ${it.level} [${it.source}] ${it.message}" }

    // region sharing

    val serviceState = graph.network.services
    val tunnelStatus = graph.network.tunnelStatus

    fun setExposure(e: dev.pockethost.data.Exposure) = io {
        if (e == dev.pockethost.data.Exposure.PUBLIC && (graph.network.relayUrl == null || !graph.network.hasRelayToken())) {
            say("Set up a relay in Settings first")
            return@io
        }
        graph.network.setExposure(projectId, e)
        say(
            when (e) {
                dev.pockethost.data.Exposure.LOCAL -> "Only this device can reach the service"
                dev.pockethost.data.Exposure.LAN -> if (graph.hosting.serviceRunning.value) "Shared on your local network (HTTPS + token)" else "Will be shared on your local network while Hosting Mode is on"
                dev.pockethost.data.Exposure.PUBLIC -> "Will be published through your relay while Hosting Mode is on"
            },
        )
    }

    suspend fun accessToken(): String = withContext(Dispatchers.IO) { graph.network.accessToken(projectId) }

    fun rotateToken() = io { graph.network.rotateToken(projectId); say("New token created. Old links no longer work.") }

    suspend fun fingerprint(): String? = withContext(Dispatchers.IO) { graph.network.certificateFingerprint() }

    // endregion

    // region telegram

    val telegramStatuses = graph.telegram.statuses

    data class TelegramBotUi(val botId: String, val username: String?, val enabled: Boolean, val path: String)

    private val _telegramBots = MutableStateFlow<List<TelegramBotUi>>(emptyList())
    val telegramBots: StateFlow<List<TelegramBotUi>> = _telegramBots.asStateFlow()

    /** Key into [telegramStatuses] for one of this project's bots. */
    fun telegramStatusKey(botId: String) = dev.pockethost.telegram.TelegramManager.statusKey(projectId, botId)

    private fun refreshTelegram() {
        _telegramBots.value = graph.telegram.bots(projectId)
            .map { TelegramBotUi(it.botId, it.username, it.enabled, it.deliveryPath) }
    }

    fun addTelegramBot(token: String) = io {
        try {
            val username = graph.telegram.addBot(projectId, token)
            say(if (graph.hosting.serviceRunning.value) "Connected @$username. Polling for updates." else "Connected @$username. Starts with Hosting Mode.")
        } catch (e: Exception) {
            say(e.message ?: "Could not add that bot")
        }
        refreshTelegram()
    }

    fun setTelegramBotEnabled(botId: String, on: Boolean) = io {
        graph.telegram.setBotEnabled(projectId, botId, on)
        say(if (!on) "Bot disabled" else if (graph.hosting.serviceRunning.value) "Polling for updates" else "Starts with Hosting Mode")
        refreshTelegram()
    }

    fun removeTelegramBot(botId: String) = io {
        graph.telegram.removeBot(projectId, botId)
        say("Bot removed")
        refreshTelegram()
    }

    // endregion

    // region data snapshots

    private val _snapshots = MutableStateFlow<List<dev.pockethost.storage.VolumeSnapshots.Snapshot>>(emptyList())
    val snapshots: StateFlow<List<dev.pockethost.storage.VolumeSnapshots.Snapshot>> = _snapshots.asStateFlow()

    fun refreshSnapshots() = viewModelScope.launch(Dispatchers.IO) { _snapshots.value = graph.snapshots.list(projectId) }

    fun createSnapshot() = io { graph.snapshots.create(projectId); _snapshots.value = graph.snapshots.list(projectId); say("Snapshot saved") }

    /** Restores a snapshot; a running project is stopped first and started again afterwards. */
    fun restoreSnapshot(id: String) = io { graph.dataImports.restoreSnapshot(projectId, id)?.let { say(it) } }

    fun deleteSnapshot(id: String) = io { graph.snapshots.delete(projectId, id); _snapshots.value = graph.snapshots.list(projectId) }

    // endregion

    /** Fetches the newest snapshot of a Git project's branch into its source (not deployed yet). */
    fun pullFromGit() = io {
        val p = graph.store.project(projectId) ?: return@io
        val ref = p.sourceRef ?: return@io say("This project was not imported from Git")
        val url = ref.substringBefore(" @ ")
        val branch = ref.substringAfter(" @ ", "").ifBlank { null }
        say("Downloading the latest source…")
        val fetched = graph.git.fetch(url, branch, graph.systemSecrets.get(dev.pockethost.security.SystemSecrets.GIT_TOKEN))
        val note = graph.projects.replaceSourceFromArchive(projectId, fetched.archive, mayFillEmptyVolumes = !graph.supervisor.isActive(projectId))
        fetched.archive.delete()
        say(note ?: "Source updated. Deploy to run it.")
        refreshData()
    }

    // region data import and export

    data class DataUi(
        val volumes: List<dev.pockethost.storage.DataImporter.VolumeInfo> = emptyList(),
        val lastImport: dev.pockethost.storage.DataRecords.ImportRecord? = null,
        val undoAvailable: Boolean = false,
        val restoreOffer: dev.pockethost.storage.DataRecords.RestoreOffer? = null,
    )

    private val _data = MutableStateFlow(DataUi())
    val data: StateFlow<DataUi> = _data.asStateFlow()

    val importState: StateFlow<dev.pockethost.storage.DataImporter.State?> = graph.dataImports.states
        .map { it[projectId] }
        .stateIn(viewModelScope, SharingStarted.Eagerly, graph.dataImports.states.value[projectId])

    /** Volume sizes walk the volume, so this runs on demand rather than on every state change. */
    fun refreshData() = viewModelScope.launch(Dispatchers.IO) {
        val rec = graph.dataRecords.lastImport(projectId)
        _data.value = DataUi(
            volumes = runCatching { graph.dataImports.volumes(projectId) }.getOrDefault(emptyList()),
            lastImport = rec,
            undoAvailable = rec != null && graph.snapshots.get(projectId, rec.snapshotId) != null,
            restoreOffer = graph.dataRecords.restoreOffer(projectId)?.takeIf { graph.snapshots.get(projectId, it.snapshotId) != null },
        )
    }

    fun importInto(volume: String, source: dev.pockethost.storage.DataImporter.Source) = io {
        graph.dataImports.stage(projectId, volume, source)?.let { say(it) }
    }

    fun commitImport(mode: dev.pockethost.storage.DataImporter.Mode) = io { graph.dataImports.commit(projectId, mode)?.let { say(it) } }

    fun cancelImport() = graph.dataImports.cancel(projectId)

    fun undoImport() = io { graph.dataImports.undoImport(projectId)?.let { say(it) } }

    fun restoreFromOffer() = io { graph.dataImports.restoreFromOffer(projectId)?.let { say(it) } }

    fun dismissRestoreOffer() = io {
        graph.dataRecords.clearRestoreOffer(projectId)
        refreshData()
    }

    fun exportVolume(volume: String, uri: android.net.Uri) = io { graph.dataImports.export(projectId, volume, uri)?.let { say(it) } }

    // endregion

    // region .env import

    data class EnvReview(val parsed: dev.pockethost.core.dataimport.EnvFile.Parsed, val existingEnv: Set<String>, val existingSecrets: Set<String>)

    private val _envReview = MutableStateFlow<EnvReview?>(null)
    val envReview: StateFlow<EnvReview?> = _envReview.asStateFlow()

    fun reviewEnvFile(uri: android.net.Uri) = io {
        val bytes = getApplication<android.app.Application>().contentResolver.openInputStream(uri)?.use { input ->
            val buf = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val n = input.read(chunk)
                if (n == -1) break
                buf.write(chunk, 0, n)
                if (buf.size() > dev.pockethost.core.dataimport.EnvFile.MAX_BYTES) throw IllegalArgumentException("That file is too large to be a .env file")
            }
            buf.toByteArray()
        } ?: throw IllegalArgumentException("Could not open the selected file")
        reviewEnv(String(bytes, Charsets.UTF_8))
    }

    fun reviewEnvText(text: String) = io { reviewEnv(text) }

    private suspend fun reviewEnv(text: String) {
        val parsed = dev.pockethost.core.dataimport.EnvFile.parse(text)
        if (parsed.entries.isEmpty()) {
            say(parsed.problems.firstOrNull() ?: "No NAME=value lines found")
            return
        }
        _envReview.value = EnvReview(parsed, graph.projects.env(projectId).map { it.name }.toSet(), graph.projects.secretNames(projectId).map { it.first }.toSet())
    }

    fun applyEnv(choices: List<dev.pockethost.project.ProjectManager.EnvChoice>) = io {
        _envReview.value = null
        if (choices.isEmpty()) return@io say("Nothing imported")
        val (env, secrets) = graph.projects.applyEnvImport(projectId, choices)
        say("Imported $env variable(s) and $secrets secret(s). Restart the project to apply them.")
    }

    fun dismissEnvReview() {
        _envReview.value = null
    }

    // endregion

    init {
        viewModelScope.launch(Dispatchers.IO) { refreshTelegram(); _snapshots.value = graph.snapshots.list(projectId) }
        refreshData()
        // Imports, undo, restores and exports finish in the background; show their result here.
        viewModelScope.launch(Dispatchers.IO) {
            graph.dataImports.results.collect { (pid, message) ->
                if (pid != projectId) return@collect
                say(message)
                _snapshots.value = graph.snapshots.list(projectId)
                refreshData()
                refresh()
            }
        }
        // A deploy can leave a restore offer behind; events change when it does.
        viewModelScope.launch(Dispatchers.IO) {
            graph.events.version.collect {
                val offer = graph.dataRecords.restoreOffer(projectId)
                if (offer != _data.value.restoreOffer) refreshData()
            }
        }
    }

    private suspend fun say(m: String) = _messages.emit(m)

    private fun io(block: suspend () -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        try {
            block()
            refresh()
        } catch (e: Exception) {
            say(e.message ?: "Something went wrong")
        }
    }
}

/** Editor state for one source file. */
class EditorViewModel(application: Application, private val projectId: String, private val path: String) : AndroidViewModel(application) {
    private val graph = (application as PocketHostApp).graph

    private val _content = MutableStateFlow<String?>(null)
    val content: StateFlow<String?> = _content.asStateFlow()

    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val text = graph.projects.readSourceFile(projectId, path)
            _content.value = text ?: ""
            if (text == null) _status.value = "New file"
        }
    }

    fun save(text: String, after: () -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        try {
            if (path.endsWith(".yaml") || path.endsWith(".yml")) {
                val parsed = ManifestParser.parse(text)
                if (path == "pockethost.yaml" && parsed is ManifestParser.Result.Error) {
                    _status.value = "Not saved: " + parsed.errors.first()
                    return@launch
                }
            }
            graph.projects.writeSourceFile(projectId, path, text)
            _status.value = "Saved. Deploy to apply."
            withContext(Dispatchers.Main) { after() }
        } catch (e: Exception) {
            _status.value = "Not saved: ${e.message}"
        }
    }
}
