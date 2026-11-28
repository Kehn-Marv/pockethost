package dev.pockethost.supervisor

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import dev.pockethost.core.crypto.SecretRedactor
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.log.LogEntry
import dev.pockethost.core.log.LogLevel
import dev.pockethost.core.manifest.Manifest
import dev.pockethost.core.manifest.ResourceProfile
import dev.pockethost.core.resource.Admission
import dev.pockethost.core.resource.AdmissionControl
import dev.pockethost.core.resource.ResourceLimits
import dev.pockethost.core.runtime.ExecutionBackend
import dev.pockethost.core.runtime.LaunchContext
import dev.pockethost.core.supervisor.LaunchPlan
import dev.pockethost.core.supervisor.WorkloadController
import dev.pockethost.core.supervisor.WorkloadListener
import dev.pockethost.core.supervisor.WorkloadSnapshot
import dev.pockethost.data.Store
import dev.pockethost.data.WorkloadRow
import dev.pockethost.deploy.DeploymentManager
import dev.pockethost.observability.EventLog
import dev.pockethost.observability.LogStore
import dev.pockethost.project.ProjectPaths
import dev.pockethost.resource.DeviceMonitor
import dev.pockethost.runtime.PythonInstallation
import dev.pockethost.runtime.PythonRuntimeProvider
import dev.pockethost.security.SecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs and tracks every project's workload.
 *
 * There is at most one [WorkloadController] per project, which is the mechanism that prevents
 * duplicate instances. Every state change is persisted with this process's [epoch], so after
 * PocketHost itself is killed the next launch can tell exactly which workloads were running and
 * reconcile them instead of trusting stale "running" rows.
 */
class Supervisor(
    context: Context,
    private val store: Store,
    private val paths: ProjectPaths,
    private val deployments: DeploymentManager,
    private val python: PythonRuntimeProvider,
    private val backend: ExecutionBackend,
    private val secrets: SecretStore,
    private val logs: LogStore,
    private val events: EventLog,
    private val device: DeviceMonitor,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext

    /** Unique per PocketHost process; stamped on every persisted workload row. */
    val epoch: String = UUID.randomUUID().toString()

    private val controllers = ConcurrentHashMap<String, WorkloadController>()
    private val _snapshots = MutableStateFlow<Map<String, WorkloadSnapshot>>(emptyMap())
    val snapshots: StateFlow<Map<String, WorkloadSnapshot>> = _snapshots.asStateFlow()

    sealed interface StartResult {
        data object Started : StartResult
        data object AlreadyRunning : StartResult
        data class Refused(val reason: String) : StartResult
    }

    private val listener = object : WorkloadListener {
        override fun onSnapshot(snapshot: WorkloadSnapshot) {
            _snapshots.update { it + (snapshot.projectId to snapshot) }
            runCatching {
                store.upsertWorkload(
                    WorkloadRow(
                        projectId = snapshot.projectId,
                        state = snapshot.state,
                        pid = snapshot.pid,
                        deploymentId = snapshot.deploymentId,
                        restartCount = snapshot.restartCount,
                        lastExitCode = snapshot.lastExitCode,
                        lastError = snapshot.lastError,
                        startedAt = snapshot.startedAt,
                        updatedAt = System.currentTimeMillis(),
                        epoch = epoch,
                    ),
                )
            }
        }

        override fun onLog(projectId: String, deploymentId: String?, entry: LogEntry) {
            logs.append(projectId, deploymentId, entry)
        }

        override fun onEvent(projectId: String, level: LogLevel, kind: String, message: String) {
            events.record(projectId, level, kind, message)
        }
    }

    fun snapshot(projectId: String): WorkloadSnapshot? = _snapshots.value[projectId]

    fun activeCount(): Int = _snapshots.value.values.count { it.state.isActive || it.state == WorkloadState.RETRY_WAIT }

    fun isActive(projectId: String): Boolean = controllers[projectId]?.isRunning == true

    /** Projects whose data is being changed (import, restore, migration): starts are refused. */
    private val held = ConcurrentHashMap.newKeySet<String>()

    /**
     * Runs [block] while no start of [projectId] is allowed, from any source (the UI, Hosting Mode
     * starting, a reboot). Used around stop, change data, start sequences, so a workload can never
     * be running while its data directory is switched underneath it.
     */
    suspend fun <T> withStartsHeld(projectId: String, block: suspend () -> T): T {
        held += projectId
        try {
            return block()
        } finally {
            held -= projectId
        }
    }

    /** Starts the project's active deployment, subject to admission control. */
    suspend fun start(projectId: String, profile: ResourceProfile, reason: String = "Started"): StartResult = withContext(Dispatchers.IO) {
        if (projectId in held) return@withContext StartResult.Refused("Its data is being changed; try again in a moment")
        val project = store.project(projectId) ?: return@withContext StartResult.Refused("Project not found")
        if (project.deletedAt != null) return@withContext StartResult.Refused("Project is in the trash")
        val depId = project.activeDeploymentId ?: return@withContext StartResult.Refused("Deploy the project before starting it")
        val deployment = deployments.get(depId) ?: return@withContext StartResult.Refused("Active deployment is missing")
        val manifest = deployments.manifestOf(deployment) ?: return@withContext StartResult.Refused("Active deployment has an invalid manifest")

        if (controllers[projectId]?.isRunning == true) return@withContext StartResult.AlreadyRunning

        // Resource admission.
        val admission = AdmissionControl.canStart(device.snapshot(activeCount()), ResourceLimits.forProfile(profile))
        if (admission is Admission.Denied) {
            events.warn(projectId, "start_refused", admission.message)
            return@withContext StartResult.Refused(admission.message)
        }

        // Port conflicts with other running projects.
        conflictingPort(projectId, manifest)?.let { return@withContext StartResult.Refused(it) }

        val controller = controllers.getOrPut(projectId) {
            WorkloadController(
                projectId = projectId,
                backend = backend,
                listener = listener,
                scope = scope,
                metrics = device,
            )
        }
        store.updateProject(project.copy(desiredRunning = true, updatedAt = System.currentTimeMillis()))
        val started = controller.start { buildPlan(projectId, deployment.id, deployment.depsKey, manifest) }
        if (!started) return@withContext StartResult.AlreadyRunning
        events.info(projectId, "workload_start", "$reason (v${deployment.version})")
        StartResult.Started
    }

    /** Stops the workload. [userInitiated] also clears the "should be running" intent. */
    suspend fun stop(projectId: String, userInitiated: Boolean = true, reason: String = "Stopped by user") {
        controllers[projectId]?.stop(reason)
        if (userInitiated) {
            store.project(projectId)?.let { store.updateProject(it.copy(desiredRunning = false, updatedAt = System.currentTimeMillis())) }
            events.info(projectId, "workload_stop", reason)
        }
    }

    suspend fun restart(projectId: String, profile: ResourceProfile, reason: String = "Restarted"): StartResult {
        controllers[projectId]?.stop("Restarting")
        return start(projectId, profile, reason)
    }

    fun pause(projectId: String): Boolean = controllers[projectId]?.pause()?.also {
        if (it) events.info(projectId, "workload_pause", "Paused")
    } ?: false

    fun resume(projectId: String): Boolean = controllers[projectId]?.resume()?.also {
        if (it) events.info(projectId, "workload_resume", "Resumed")
    } ?: false

    /** Stops everything, for example when Hosting Mode is turned off. Keeps "desired" intent. */
    suspend fun stopAll(reason: String) {
        controllers.values.map { c -> scope.launch { c.stop(reason) } }.forEach { it.join() }
    }

    /**
     * Waits for a freshly started workload to settle and reports whether it became healthy. Used by
     * deploys to decide on automatic rollback.
     */
    suspend fun awaitSettled(projectId: String, timeoutMs: Long): WorkloadState? {
        val controller = controllers[projectId] ?: return null
        return withTimeoutOrNull(timeoutMs) {
            controller.state.first { s ->
                s.state == WorkloadState.RUNNING || s.state == WorkloadState.DEGRADED ||
                    s.state == WorkloadState.FAILED || s.state == WorkloadState.RETRY_WAIT ||
                    s.state == WorkloadState.STOPPED
            }.state
        } ?: controller.state.value.state
    }

    data class OneOffResult(val exitCode: Int?, val timedOut: Boolean, val error: String?) {
        val succeeded: Boolean get() = exitCode == 0 && !timedOut && error == null

        fun describe(): String = when {
            error != null -> error
            timedOut -> "it did not finish in time and was stopped"
            else -> WorkloadController.describeExit(exitCode ?: -1)
        }
    }

    /**
     * Runs [command] once with [deployment]'s code and the project's data, environment, secrets
     * and filesystem guard, exactly as the workload would run, and waits for it to exit. Output
     * goes to the project's logs (prefixed with [label], secrets masked). Used for `migrate:`.
     */
    suspend fun runOneOff(
        projectId: String,
        deployment: dev.pockethost.data.Deployment,
        manifest: Manifest,
        command: String,
        label: String,
        timeoutMillis: Long,
    ): OneOffResult = withContext(Dispatchers.IO) {
        val plan = try {
            buildPlan(projectId, deployment.id, deployment.depsKey, manifest.copy(start = command))
        } catch (e: Exception) {
            return@withContext OneOffResult(null, false, "could not prepare it: ${e.message}")
        }
        fun log(level: LogLevel, text: String) =
            logs.append(projectId, deployment.id, LogEntry(System.currentTimeMillis(), level, dev.pockethost.core.log.LogSource.DEPLOY, "[$label] $text"))
        log(LogLevel.INFO, "Running: $command")
        val handle = try {
            backend.launch(plan.spec)
        } catch (e: Exception) {
            log(LogLevel.ERROR, "Could not start: ${e.message}")
            return@withContext OneOffResult(null, false, "could not start: ${e.message}")
        }
        val pump = scope.launch(Dispatchers.IO) {
            handle.output.collect { line ->
                val text = dev.pockethost.core.supervisor.LogClassifier.truncate(plan.redactor.redact(line.text))
                logs.append(projectId, deployment.id, LogEntry(line.epochMillis, dev.pockethost.core.supervisor.LogClassifier.classify(line.stream, line.text), dev.pockethost.core.log.LogSource.DEPLOY, "[$label] $text"))
            }
        }
        val code = withTimeoutOrNull(timeoutMillis) { handle.awaitExit() }
        if (code == null) {
            handle.terminate(10_000)
            log(LogLevel.ERROR, "Stopped after ${timeoutMillis / 1000}s without finishing")
        }
        withTimeoutOrNull(3_000) { pump.join() }
        pump.cancel()
        if (code != null) log(if (code == 0) LogLevel.INFO else LogLevel.ERROR, "Finished: ${WorkloadController.describeExit(code)}")
        OneOffResult(code, code == null, null)
    }

    private suspend fun buildPlan(projectId: String, deploymentId: String, depsKey: String?, manifest: Manifest): LaunchPlan {
        val descriptor = python.prepare()
        val appDir = paths.deploymentApp(projectId, deploymentId)
        if (!appDir.isDirectory) error("Deployment files are missing; redeploy the project")
        val depsDir = depsKey?.let { paths.deps(projectId, it) }

        val allSecrets = secrets.reveal(projectId)
        // Reserved (ph.*) credentials such as the Telegram token are never injected into the workload.
        val secretValues = allSecrets.filterKeys { !secrets.isReserved(it) }
        val env = LinkedHashMap<String, String>()
        env.putAll(manifest.env)
        store.env(projectId).forEach { env[it.name] = it.value } // UI overrides manifest
        for (name in manifest.secrets) {
            secretValues[name]?.let { env[name] = it }
        }
        // Secrets added in the UI but not declared in the manifest are injected too.
        secretValues.forEach { (k, v) -> env.putIfAbsent(k, v) }

        manifest.ports.firstOrNull()?.let { env["PORT"] = it.port.toString() }
        manifest.ports.forEach { env["PORT_${it.name.uppercase().replace('-', '_')}"] = it.port.toString() }
        val defaultVolume = manifest.volumes.firstOrNull()?.name ?: DeploymentManager.DEFAULT_VOLUME
        env["POCKETHOST_DATA_DIR"] = paths.volume(projectId, defaultVolume).apply { mkdirs() }.absolutePath
        manifest.volumes.forEach { v ->
            env["POCKETHOST_VOLUME_${v.name.uppercase().replace('-', '_')}"] = paths.volume(projectId, v.name).absolutePath
        }
        env["POCKETHOST_PROJECT"] = manifest.name
        env["POCKETHOST_DEPLOYMENT"] = deploymentId

        // Tell the workload which Telegram bots PocketHost polls for it, so it can route each update
        // (by the X-PocketHost-Bot header or the per-bot path) and reply as the right bot. Only the
        // bot id, @username and delivery path are published here — never the tokens, which stay with
        // PocketHost. Changes apply on the next start/restart, like every other variable.
        store.telegramBots(projectId).filter { it.enabled }.takeIf { it.isNotEmpty() }?.let { bots ->
            env["POCKETHOST_TELEGRAM_BOTS"] = buildJsonArray {
                for (b in bots) add(
                    buildJsonObject {
                        put("id", b.botId)
                        put("username", b.username)
                        put("path", b.deliveryPath)
                    },
                )
            }.toString()
        }

        val ctx = LaunchContext(
            manifest = manifest,
            projectWorkingDir = appDir.absolutePath,
            projectDepsDir = depsDir?.absolutePath ?: "",
            resolvedEnv = env,
            homeDir = paths.home(projectId).apply { mkdirs() }.absolutePath,
            tmpDir = paths.tmp(projectId).apply { mkdirs() }.absolutePath,
            // This project's own tree (deployments, deps, volumes, home) and nothing else.
            allowedPaths = listOf(paths.root(projectId).absolutePath),
        )
        val spec = python.buildExecSpec(descriptor, ctx)

        val healthPort = manifest.health.port?.let { name -> manifest.ports.firstOrNull { it.name == name }?.port }
        return LaunchPlan(
            deploymentId = deploymentId,
            spec = spec,
            manifest = manifest,
            // Mask every secret this project has, including reserved ones it never receives.
            redactor = SecretRedactor(allSecrets.values),
            healthPort = healthPort,
        )
    }

    private fun conflictingPort(projectId: String, manifest: Manifest): String? {
        val wanted = manifest.ports.map { it.port }.toSet()
        if (wanted.isEmpty()) return null
        for ((otherId, snap) in _snapshots.value) {
            if (otherId == projectId || !(snap.state.isActive || snap.state == WorkloadState.RETRY_WAIT)) continue
            val other = store.project(otherId) ?: continue
            val dep = other.activeDeploymentId?.let { deployments.get(it) } ?: continue
            val otherPorts = deployments.manifestOf(dep)?.ports?.map { it.port }?.toSet() ?: continue
            val clash = wanted intersect otherPorts
            if (clash.isNotEmpty()) return "Port ${clash.first()} is already used by running project '${other.name}'"
        }
        return null
    }

    /**
     * Crash recovery, run once per PocketHost process before anything is started.
     *
     * Rows from an older epoch describe workloads owned by a PocketHost process that no longer
     * exists. Android kills an app's child processes with it, but we verify: any surviving process
     * that is provably ours (by PID *and* command line, to guard against PID reuse) is killed so no
     * orphan keeps running untracked. The rows are then rewritten to a truthful resting state.
     */
    fun reconcileAfterRestart(): List<String> {
        val exitReason = lastExitReason()
        val reconciled = mutableListOf<String>()
        for (row in store.workloads()) {
            if (row.epoch == epoch) continue
            val wasActive = row.state.isActive || row.state == WorkloadState.RETRY_WAIT
            if (!wasActive) continue
            val pid = row.pid
            if (pid != null && device.processMatches(pid, PythonInstallation.LAUNCHER_LIB)) {
                runCatching { android.os.Process.killProcess(pid.toInt()) }
                events.warn(row.projectId, "orphan_killed", "Killed an orphaned process (pid $pid) left by the previous session")
            }
            val note = "Stopped because the previous PocketHost session ended" + (exitReason?.let { " ($it)" } ?: "")
            store.upsertWorkload(row.copy(state = WorkloadState.STOPPED, pid = null, lastError = note, updatedAt = System.currentTimeMillis(), epoch = epoch))
            _snapshots.update { it + (row.projectId to WorkloadSnapshot(row.projectId, WorkloadState.STOPPED, deploymentId = row.deploymentId, lastError = note, stateSince = System.currentTimeMillis())) }
            reconciled += row.projectId
        }
        if (reconciled.isNotEmpty()) {
            events.warn(null, "session_recovered", "Recovered ${reconciled.size} workload(s) after the previous session ended" + (exitReason?.let { ": $it" } ?: ""))
        }
        // Seed snapshots for resting rows so the UI shows last-known status.
        for (row in store.workloads()) {
            if (_snapshots.value.containsKey(row.projectId)) continue
            _snapshots.update { it + (row.projectId to WorkloadSnapshot(row.projectId, row.state, deploymentId = row.deploymentId, lastExitCode = row.lastExitCode, lastError = row.lastError, stateSince = row.updatedAt)) }
        }
        return reconciled
    }

    /** Why the previous PocketHost process ended, from ApplicationExitInfo (Android 11+). */
    fun lastExitReason(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = runCatching { am.getHistoricalProcessExitReasons(appContext.packageName, 0, 1).firstOrNull() }.getOrNull() ?: return null
        return describe(info)
    }

    /**
     * Plain-language reason. ApplicationExitInfo.description is internal debugging text from the
     * system (for example "[INVALID START] killedByAm=true"), so it is never shown to the user.
     */
    private fun describe(info: ApplicationExitInfo): String = when (info.reason) {
        ApplicationExitInfo.REASON_USER_REQUESTED -> "force-stopped or stopped by the user"
        ApplicationExitInfo.REASON_USER_STOPPED -> "stopped by the user from the system's app controls"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "closed by Android to free memory"
        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "PocketHost crashed"
        ApplicationExitInfo.REASON_ANR -> "PocketHost stopped responding"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "closed by Android for excessive resource use"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "a permission was changed"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "a component it depends on stopped"
        ApplicationExitInfo.REASON_SIGNALED -> "terminated by signal ${info.status}"
        ApplicationExitInfo.REASON_EXIT_SELF -> "exited on its own"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "failed to start"
        REASON_PACKAGE_STATE_CHANGE -> "the app was disabled or changed"
        REASON_PACKAGE_UPDATED -> "PocketHost was updated or reinstalled"
        REASON_FREEZER -> "frozen by Android in the background"
        else -> "closed by the system"
    } + " (" + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(info.timestamp)) + ")"

    private companion object {
        // Constants added after the SDK level this file targets at minimum; values from the platform.
        const val REASON_PACKAGE_STATE_CHANGE = 15
        const val REASON_PACKAGE_UPDATED = 16
        const val REASON_FREEZER = 14
    }
}
