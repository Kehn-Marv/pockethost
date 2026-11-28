package dev.pockethost.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.pockethost.AppGraph
import dev.pockethost.Operations
import dev.pockethost.PocketHostApp
import dev.pockethost.core.manifest.ResourceProfile
import dev.pockethost.core.resource.ResourceSnapshot
import dev.pockethost.core.supervisor.WorkloadSnapshot
import dev.pockethost.data.Deployment
import dev.pockethost.data.EventRecord
import dev.pockethost.data.Project
import dev.pockethost.diagnostics.Diagnostics
import dev.pockethost.network.ConnectivityMonitor
import dev.pockethost.project.FileOps
import dev.pockethost.project.ProjectManager
import dev.pockethost.project.Templates
import dev.pockethost.resource.DeviceMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * App-wide UI state and actions. Every read of the database happens on an IO dispatcher; the UI only
 * ever receives immutable snapshots, so a busy workload can never block a frame.
 */
class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as PocketHostApp
    val ready: StateFlow<Boolean> = app.ready
    val startupError: StateFlow<String?> = app.startupError

    private val graph: AppGraph get() = app.graph

    data class ProjectRow(
        val project: Project,
        val snapshot: WorkloadSnapshot?,
        val activeVersion: Int?,
        val port: Int?,
    )

    data class HomeState(
        val hostingEnabled: Boolean = false,
        val serviceRunning: Boolean = false,
        val profile: ResourceProfile = ResourceProfile.BALANCED,
        val projects: List<ProjectRow> = emptyList(),
        val network: ConnectivityMonitor.State = ConnectivityMonitor.State(),
        val resources: ResourceSnapshot? = null,
        val battery: DeviceMonitor.Battery? = null,
        val storage: DeviceMonitor.StorageInfo? = null,
        val events: List<EventRecord> = emptyList(),
        val recovered: Int = 0,
        val lastExitReason: String? = null,
    )

    private val _home = MutableStateFlow(HomeState())
    val home: StateFlow<HomeState> = _home.asStateFlow()

    private val _deployments = MutableStateFlow<List<Pair<Deployment, String>>>(emptyList())
    val deployments: StateFlow<List<Pair<Deployment, String>>> = _deployments.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    /** Set when an action needs Hosting Mode; the UI shows a prompt to turn it on. */
    private val _hostingPrompt = MutableStateFlow<String?>(null)
    val hostingPrompt: StateFlow<String?> = _hostingPrompt.asStateFlow()

    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    val busy: StateFlow<Set<String>> = _busy.asStateFlow()

    init {
        viewModelScope.launch {
            ready.first { it }
            withContext(Dispatchers.IO) { refreshAll() }
            launch {
                combine(
                    graph.hosting.enabled,
                    graph.hosting.serviceRunning,
                    graph.supervisor.snapshots,
                    graph.connectivity.state,
                    graph.events.version,
                ) { _, _, _, _, _ -> Unit }.collect { withContext(Dispatchers.IO) { refreshAll() } }
            }
            // Resources change continuously; sample them on a slow tick rather than per frame.
            launch(Dispatchers.IO) {
                while (isActive) {
                    delay(5_000)
                    refreshResources()
                }
            }
        }
    }

    private fun refreshAll() {
        val g = graph
        val snaps = g.supervisor.snapshots.value
        val rows = g.store.projects().map { p ->
            val dep = p.activeDeploymentId?.let { g.deployments.get(it) }
            val manifest = dep?.let { g.deployments.manifestOf(it) }
            ProjectRow(p, snaps[p.id], dep?.version, manifest?.ports?.firstOrNull()?.port)
        }
        val names = rows.associate { it.project.id to it.project.name }
        _home.value = _home.value.copy(
            hostingEnabled = g.hosting.enabled.value,
            serviceRunning = g.hosting.serviceRunning.value,
            profile = g.hosting.profile.value,
            projects = rows,
            network = g.connectivity.state.value,
            events = g.events.recent(50),
            recovered = g.recoveredOnStartup.size,
        )
        _deployments.value = g.store.recentDeployments(100).map { it to (names[it.projectId] ?: "deleted project") }
        refreshResources()
    }

    private fun refreshResources() {
        val g = graph
        _home.value = _home.value.copy(
            resources = g.device.snapshot(g.supervisor.activeCount()),
            battery = g.device.battery(),
            storage = g.device.storage(),
        )
    }

    fun loadLastExitReason() = io {
        _home.value = _home.value.copy(lastExitReason = graph.supervisor.lastExitReason())
    }

    // region hosting

    fun enableHosting() = io {
        graph.hosting.enable()
        _hostingPrompt.value = null
        say("Hosting Mode is on")
    }

    /** Turns Hosting Mode on and then starts [projectId], in that order (one action for the user). */
    fun enableHostingAndStart(projectId: String) = busyIo("start:$projectId") {
        _hostingPrompt.value = null
        graph.hosting.enable()
        report(graph.operations.start(projectId), projectId)
    }

    fun disableHosting() = io {
        graph.hosting.disable()
        say("Hosting Mode is off; workloads stopped")
    }

    fun dismissHostingPrompt() { _hostingPrompt.value = null }

    /** Re-asserts Hosting Mode when the UI opens after the service was killed. */
    fun reconcileHostingOnForeground() = io {
        if (graph.hosting.enabled.value && !graph.hosting.serviceRunning.value) graph.hosting.enable()
    }

    fun setProfile(p: ResourceProfile) = io { graph.hosting.setProfile(p) }

    // endregion

    // region project actions

    fun deploy(projectId: String) = busyIo("deploy:$projectId") { report(graph.operations.deploy(projectId), projectId) }
    fun start(projectId: String) = busyIo("start:$projectId") { report(graph.operations.start(projectId), projectId) }
    fun stop(projectId: String) = busyIo("stop:$projectId") { report(graph.operations.stop(projectId), projectId) }
    fun restart(projectId: String) = busyIo("restart:$projectId") { report(graph.operations.restart(projectId), projectId) }
    fun pause(projectId: String) = io { report(graph.operations.pause(projectId), projectId) }
    fun resume(projectId: String) = io { report(graph.operations.resume(projectId), projectId) }
    fun rollback(projectId: String, deploymentId: String) = busyIo("rollback:$projectId") { report(graph.operations.rollback(projectId, deploymentId), projectId) }

    fun createFromTemplate(templateId: String, name: String, onCreated: (String) -> Unit) = io {
        when (val r = graph.projects.createFromTemplate(templateId, name)) {
            is ProjectManager.CreateResult.Created -> {
                withContext(Dispatchers.Main) { onCreated(r.project.id) }
                say("Created ${r.project.name}")
            }
            is ProjectManager.CreateResult.Rejected -> say(r.reason)
        }
        refreshAll()
    }

    fun importZip(uri: Uri, name: String, onCreated: (String) -> Unit) = busyIo("import") {
        handleCreate(graph.projects.importZip(app.contentResolver, uri, name), onCreated)
    }

    fun importFolder(uri: Uri, name: String, onCreated: (String) -> Unit) = busyIo("import") {
        handleCreate(graph.projects.importFolder(app.contentResolver, uri, name), onCreated)
    }

    private suspend fun handleCreate(r: ProjectManager.CreateResult, onCreated: (String) -> Unit) {
        when (r) {
            is ProjectManager.CreateResult.Created -> {
                withContext(Dispatchers.Main) { onCreated(r.project.id) }
                say("Imported ${r.project.name}")
            }
            is ProjectManager.CreateResult.Rejected -> say(r.reason)
        }
        refreshAll()
    }

    /** Imports a snapshot of a Git repository branch (download is resumable and retried). */
    fun importGit(url: String, ref: String?, name: String, onCreated: (String) -> Unit) = busyIo("import") {
        say("Downloading ${url.substringAfter("://")}…")
        val token = graph.systemSecrets.get(dev.pockethost.security.SystemSecrets.GIT_TOKEN)
        val fetched = try {
            graph.git.fetch(url, ref, token)
        } catch (e: dev.pockethost.project.GitImporter.GitImportException) {
            say(e.message ?: "Import failed")
            return@busyIo
        }
        val sourceRef = url.trim() + (fetched.resolvedRef?.let { " @ $it" } ?: "")
        val r = graph.projects.importGitArchive(fetched.archive, name, sourceRef)
        fetched.archive.delete()
        handleCreate(r, onCreated)
    }

    // region backups and settings

    fun createBackup(uri: Uri, passphrase: CharArray, includeSecrets: Boolean) = busyIo("backup") {
        try {
            val ids = graph.store.projects().map { it.id }
            app.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                graph.backups.create(out, ids, passphrase, includeSecrets)
            } ?: throw IllegalStateException("Could not open the destination file")
            say("Backup saved (${ids.size} project(s)). Keep the passphrase: it cannot be recovered.")
        } finally {
            passphrase.fill(' ')
        }
    }

    fun restoreBackup(uri: Uri, passphrase: CharArray) = busyIo("backup") {
        try {
            val result = app.contentResolver.openInputStream(uri)?.use { input ->
                graph.backups.restore(input, passphrase, java.io.File(app.cacheDir, "restore"))
            } ?: throw IllegalStateException("Could not open the backup file")
            say(
                "Restored ${result.restored.size} project(s)" +
                    (if (result.renamed.isNotEmpty()) " (renamed: ${result.renamed.entries.joinToString { "${it.key}→${it.value}" }})" else "") +
                    (if (!result.includedSecrets) ". Secrets were not in the backup; add them again." else "") + " Deploy to run.",
            )
        } catch (e: dev.pockethost.core.backup.BackupFormat.WrongPassphraseException) {
            say("Wrong passphrase, or not a PocketHost backup")
        } finally {
            passphrase.fill(' ')
        }
        refreshAll()
    }

    data class RelaySettings(val url: String?, val hasToken: Boolean, val hasGitToken: Boolean)

    fun relaySettings(): RelaySettings = RelaySettings(graph.network.relayUrl, graph.network.hasRelayToken(), graph.systemSecrets.has(dev.pockethost.security.SystemSecrets.GIT_TOKEN))

    fun validateRelayUrl(url: String): String? = graph.network.validateRelayUrl(url)

    fun setRelay(url: String, token: String?) = io {
        graph.network.relayUrl = url
        if (token != null) graph.network.setRelayToken(token)
        if (graph.hosting.serviceRunning.value) graph.network.apply()
        say("Relay saved")
    }

    fun clearRelay() = io {
        graph.network.relayUrl = null
        graph.network.setRelayToken(null)
        graph.network.apply()
        say("Relay removed")
    }

    fun setGitToken(token: String?) = io {
        graph.systemSecrets.put(dev.pockethost.security.SystemSecrets.GIT_TOKEN, token?.takeIf { it.isNotBlank() })
        say(if (token.isNullOrBlank()) "Git token removed" else "Git token saved (encrypted)")
    }

    val tunnelStatus get() = graph.network.tunnelStatus

    // endregion

    // region jobs

    fun failedJobs(): List<dev.pockethost.core.reliability.JobRecord> =
        graph.store.jobs(100, dev.pockethost.core.reliability.JobStatus.DEAD_LETTER) +
            graph.store.jobs(100, dev.pockethost.core.reliability.JobStatus.RETRY_WAIT)

    fun retryJob(id: String) = io { say(if (graph.jobs.engine.retryNow(id)) "Retrying" else "Job cannot be retried") }

    fun cancelJob(id: String) = io { say(if (graph.jobs.engine.cancel(id)) "Cancelled" else "Job cannot be cancelled") }

    // endregion

    fun validateName(name: String): String? = runCatching { graph.projects.validateName(name) }.getOrNull()

    fun suggestName(base: String): String {
        val existing = _home.value.projects.map { it.project.name }.toSet()
        if (base !in existing) return base
        var i = 2
        while ("$base-$i" in existing) i++
        return "$base-$i"
    }

    fun templates() = Templates.all()

    fun trash(projectId: String) = io {
        graph.supervisor.stop(projectId, reason = "Moved to trash")
        graph.projects.trash(projectId)
        say("Moved to trash. You can restore it from Storage for 7 days.")
        refreshAll()
    }

    fun restore(projectId: String) = io {
        val err = graph.projects.restore(projectId)
        say(err ?: "Restored")
        refreshAll()
    }

    fun purge(projectId: String) = io {
        graph.projects.purge(projectId)
        say("Permanently deleted")
        refreshAll()
    }

    // endregion

    // region storage

    data class ProjectUsage(val project: Project, val sourceBytes: Long, val deploymentBytes: Long, val depsBytes: Long, val volumeBytes: Long) {
        val total get() = sourceBytes + deploymentBytes + depsBytes + volumeBytes
    }

    suspend fun storageUsage(): Pair<List<ProjectUsage>, List<Project>> = withContext(Dispatchers.IO) {
        val p = graph.paths
        val usage = graph.store.projects().map { proj ->
            ProjectUsage(
                proj,
                FileOps.directorySize(p.source(proj.id)),
                FileOps.directorySize(p.deployments(proj.id)),
                FileOps.directorySize(p.depsRoot(proj.id)),
                FileOps.directorySize(p.volumes(proj.id)),
            )
        }
        usage to graph.projects.trash()
    }

    // endregion

    suspend fun diagnostics(): Diagnostics.Report = withContext(Dispatchers.IO) { Diagnostics(graph).run() }

    fun settings(): Settings = Settings(graph.hosting.startOnBoot, graph.hosting.keepCpuAwake)

    data class Settings(val startOnBoot: Boolean, val keepCpuAwake: Boolean)

    fun setStartOnBoot(v: Boolean) = io { graph.hosting.startOnBoot = v }
    fun setKeepCpuAwake(v: Boolean) = io {
        graph.hosting.keepCpuAwake = v
        if (graph.hosting.serviceRunning.value) graph.hosting.enable() // re-applies the wake lock
    }

    fun isIgnoringBatteryOptimizations(): Boolean = runCatching { graph.device.isIgnoringBatteryOptimizations() }.getOrDefault(false)

    private suspend fun report(outcome: Operations.Outcome, projectId: String) {
        when (outcome) {
            is Operations.Outcome.Ok -> say(outcome.message)
            is Operations.Outcome.Failed -> say(outcome.message)
            Operations.Outcome.NeedsHosting -> _hostingPrompt.value = projectId
        }
        refreshAll()
    }

    private suspend fun say(msg: String) = _messages.emit(msg)

    /** Shows [msg] in the app-wide snackbar. */
    fun notify(msg: String) {
        _messages.tryEmit(msg)
    }

    private fun io(block: suspend () -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        try {
            block()
        } catch (e: Exception) {
            say(e.message ?: e::class.simpleName ?: "Something went wrong")
        }
    }

    private fun busyIo(key: String, block: suspend () -> Unit) = io {
        _busy.value = _busy.value + key
        try {
            block()
        } finally {
            _busy.value = _busy.value - key
        }
    }
}
