package dev.pockethost.deploy

import dev.pockethost.core.log.LogEntry
import dev.pockethost.core.log.LogLevel
import dev.pockethost.core.log.LogSource
import dev.pockethost.core.manifest.Manifest
import dev.pockethost.core.manifest.ManifestParser
import dev.pockethost.core.manifest.ManifestValidator
import dev.pockethost.core.runtime.DependencyResult
import dev.pockethost.core.runtime.LaunchContext
import dev.pockethost.core.runtime.RuntimeLog
import dev.pockethost.core.util.IdGenerator
import dev.pockethost.data.Deployment
import dev.pockethost.data.DeploymentStatus
import dev.pockethost.data.Store
import dev.pockethost.observability.EventLog
import dev.pockethost.observability.LogStore
import dev.pockethost.project.FileOps
import dev.pockethost.project.ProjectManager
import dev.pockethost.project.ProjectPaths
import dev.pockethost.runtime.PythonRuntimeProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Builds immutable, versioned deployments.
 *
 * A deployment is a snapshot of the project source taken at deploy time, plus its installed
 * dependencies and an integrity manifest. Building never touches the currently active deployment,
 * so a failed build or a bad release can never destroy the last working version: activation is a
 * single pointer change in the database, and rollback is the same change in reverse.
 */
class DeploymentManager(
    private val store: Store,
    private val paths: ProjectPaths,
    private val projects: ProjectManager,
    private val python: PythonRuntimeProvider,
    private val logs: LogStore,
    private val events: EventLog,
    private val ids: IdGenerator = IdGenerator(),
) {
    sealed interface BuildResult {
        data class Ready(val deployment: Deployment, val manifest: Manifest) : BuildResult
        data class Failed(val reason: String, val deployment: Deployment?) : BuildResult
    }

    private val locks = ConcurrentHashMap<String, Mutex>()

    fun history(projectId: String): List<Deployment> = store.deployments(projectId)

    fun get(deploymentId: String): Deployment? = store.deployment(deploymentId)

    fun manifestOf(d: Deployment): Manifest? = (ManifestParser.parse(d.manifestYaml) as? ManifestParser.Result.Ok)?.manifest

    /** Builds a new deployment from the current project source. Does not activate it. */
    suspend fun build(projectId: String, note: String? = null): BuildResult = lock(projectId).withLock {
        withContext(Dispatchers.IO) { buildLocked(projectId, note) }
    }

    private suspend fun buildLocked(projectId: String, note: String?): BuildResult {
        val project = store.project(projectId) ?: return BuildResult.Failed("Project not found", null)
        val manifestText = projects.readManifestText(projectId)
            ?: return BuildResult.Failed("${ProjectManager.MANIFEST} not found in the project", null)

        val manifest = when (val parsed = ManifestParser.parse(manifestText)) {
            is ManifestParser.Result.Ok -> parsed.manifest
            is ManifestParser.Result.Error -> return BuildResult.Failed("Invalid manifest: " + parsed.errors.joinToString("; "), null)
        }

        val version = store.nextDeploymentVersion(projectId)
        val depId = ids.newId("dep")
        var deployment = Deployment(
            id = depId, projectId = projectId, version = version, status = DeploymentStatus.BUILDING,
            manifestYaml = manifestText, sourceChecksum = null, depsKey = null,
            message = note, createdAt = System.currentTimeMillis(), finishedAt = null,
        )
        store.insertDeployment(deployment)
        log(projectId, depId, LogLevel.INFO, "Building v$version of ${project.name}")

        try {
            // 1. Immutable snapshot of the source. Folders that volumes replace are data, not code,
            //    so they are not copied into every deployment.
            val deployDir = paths.deployment(projectId, depId)
            val appDir = paths.deploymentApp(projectId, depId)
            FileOps.deleteTree(deployDir)
            val volumePaths = manifest.volumes.map { ManifestValidator.normalizeVolumePath(it.path) }.filter { it.isNotEmpty() }.toSet()
            val copied = FileOps.copyTree(paths.source(projectId), appDir, excludeRelative = volumePaths)
            log(projectId, depId, LogLevel.INFO, "Snapshot: $copied files")

            // 2. Volumes: seed an empty volume from a matching source folder, then link it in.
            for (vol in manifest.volumes) {
                val rel = ManifestValidator.normalizeVolumePath(vol.path)
                val volDir = paths.volume(projectId, vol.name).apply { mkdirs() }
                val inSource = File(paths.source(projectId), rel)
                if (inSource.isDirectory && !FileOps.isSymlink(inSource) && !inSource.list().isNullOrEmpty()) {
                    if (volDir.list().isNullOrEmpty()) {
                        FileOps.copyTree(inSource, volDir)
                        log(projectId, depId, LogLevel.INFO, "Seeded volume '${vol.name}' from the source folder $rel/")
                    } else {
                        log(
                            projectId, depId, LogLevel.WARN,
                            "The source folder $rel/ was not copied into volume '${vol.name}' because the volume already has data. " +
                                "Use Import data on the Overview tab to replace or merge it.",
                        )
                    }
                }
                val inSnapshot = File(appDir, rel)
                if (inSnapshot.exists() && !FileOps.isSymlink(inSnapshot)) FileOps.deleteTree(inSnapshot) // e.g. a file at that path
                FileOps.symlink(volDir, inSnapshot)
            }
            paths.volume(projectId, DEFAULT_VOLUME).mkdirs()

            // 3. Integrity manifest (regular files only; volume links are excluded by design).
            val sums = FileOps.checksums(appDir)
            val aggregate = FileOps.aggregate(sums)
            FileOps.writeAtomic(
                File(deployDir, CHECKSUMS),
                sums.joinToString("\n", postfix = "\n") { "${it.second}  ${it.first}" }.toByteArray(),
            )

            // 4. Dependencies, shared between deployments with an identical dependency set.
            val depsKey = python.dependencyKey(manifest, appDir)
            if (depsKey != null) {
                val depsDir = paths.deps(projectId, depsKey)
                if (File(depsDir, DEPS_COMPLETE).exists()) {
                    log(projectId, depId, LogLevel.INFO, "Dependencies unchanged; reusing installed set $depsKey")
                } else {
                    log(projectId, depId, LogLevel.INFO, "Installing dependencies")
                    val staging = File(depsDir.parentFile, "${depsDir.name}.tmp")
                    FileOps.deleteTree(staging)
                    val ctx = LaunchContext(
                        manifest = manifest,
                        projectWorkingDir = appDir.absolutePath,
                        projectDepsDir = staging.absolutePath,
                        resolvedEnv = emptyMap(),
                        homeDir = paths.home(projectId).absolutePath,
                        tmpDir = paths.tmp(projectId).absolutePath,
                        allowedPaths = listOf(paths.root(projectId).absolutePath),
                    )
                    val result = python.installDependencies(ctx, RuntimeLog { line -> log(projectId, depId, LogLevel.INFO, line, LogSource.DEPLOY) })
                    if (result is DependencyResult.Failure) {
                        FileOps.deleteTree(staging)
                        throw BuildFailure(result.reason)
                    }
                    FileOps.deleteTree(depsDir)
                    if (!staging.renameTo(depsDir)) throw BuildFailure("Could not finalise the dependency install")
                    File(depsDir, DEPS_COMPLETE).writeText(System.currentTimeMillis().toString())
                }
            }

            // 5. Freeze the code.
            FileOps.makeReadOnly(appDir)

            deployment = deployment.copy(
                status = DeploymentStatus.READY,
                sourceChecksum = aggregate,
                depsKey = depsKey,
                finishedAt = System.currentTimeMillis(),
            )
            store.updateDeployment(deployment)
            log(projectId, depId, LogLevel.INFO, "v$version is ready (checksum ${aggregate.take(12)})")
            events.info(projectId, "deploy_built", "Built v$version")
            return BuildResult.Ready(deployment, manifest)
        } catch (e: Exception) {
            val reason = (e as? BuildFailure)?.message ?: "${e::class.simpleName}: ${e.message}"
            deployment = deployment.copy(status = DeploymentStatus.FAILED, message = reason, finishedAt = System.currentTimeMillis())
            store.updateDeployment(deployment)
            log(projectId, depId, LogLevel.ERROR, "Build failed: $reason")
            events.error(projectId, "deploy_failed", "v$version failed to build: $reason")
            FileOps.deleteTree(paths.deployment(projectId, depId))
            return BuildResult.Failed(reason, deployment)
        }
    }

    /** Points the project at [deploymentId]. The caller restarts the workload if it is running. */
    fun activate(projectId: String, deploymentId: String) {
        val d = store.deployment(deploymentId) ?: error("Deployment not found")
        require(d.projectId == projectId && d.status == DeploymentStatus.READY) { "Only a ready deployment of this project can be activated" }
        val p = store.project(projectId) ?: error("Project not found")
        store.updateProject(p.copy(activeDeploymentId = deploymentId, updatedAt = System.currentTimeMillis()))
        events.info(projectId, "deploy_activated", "v${d.version} is now active")
    }

    fun markFailed(deploymentId: String, reason: String) {
        val d = store.deployment(deploymentId) ?: return
        store.updateDeployment(d.copy(status = DeploymentStatus.FAILED, message = reason, finishedAt = d.finishedAt ?: System.currentTimeMillis()))
    }

    /** The newest READY deployment other than [excluding], used for automatic rollback. */
    fun previousReady(projectId: String, excluding: String): Deployment? =
        store.deployments(projectId).firstOrNull { it.status == DeploymentStatus.READY && it.id != excluding }

    /** Recomputes checksums for a deployment and reports any file that changed or disappeared. */
    fun verify(projectId: String, deploymentId: String): List<String> {
        val dir = paths.deployment(projectId, deploymentId)
        val manifestFile = File(dir, CHECKSUMS)
        if (!manifestFile.exists()) return listOf("Integrity manifest is missing")
        val expected = manifestFile.readLines().filter { it.isNotBlank() }.associate {
            val sum = it.substringBefore("  ")
            val path = it.substringAfter("  ")
            path to sum
        }
        val actual = FileOps.checksums(File(dir, "app")).toMap()
        val problems = mutableListOf<String>()
        for ((path, sum) in expected) {
            when (val a = actual[path]) {
                null -> problems += "missing: $path"
                sum -> Unit
                else -> problems += "modified: $path (${a.take(8)} != ${sum.take(8)})"
            }
        }
        for (path in actual.keys - expected.keys) problems += "unexpected: $path"
        return problems
    }

    /**
     * Crash recovery: a deployment still BUILDING when PocketHost starts was interrupted by process
     * death. It is marked INTERRUPTED (never silently resumed) and its partial files are removed.
     */
    fun reconcileInterrupted(): Int {
        val stuck = store.deploymentsWithStatus(DeploymentStatus.BUILDING)
        for (d in stuck) {
            store.updateDeployment(d.copy(status = DeploymentStatus.INTERRUPTED, message = "Interrupted: PocketHost stopped during the build", finishedAt = System.currentTimeMillis()))
            FileOps.deleteTree(paths.deployment(d.projectId, d.id))
            events.warn(d.projectId, "deploy_interrupted", "v${d.version} was interrupted by an app restart; deploy again to retry")
        }
        return stuck.size
    }

    /** Deletes old deployments, keeping the active one and the newest [keep] ready ones. */
    fun prune(projectId: String, keep: Int = 5) {
        val project = store.project(projectId) ?: return
        val all = store.deployments(projectId)
        val ready = all.filter { it.status == DeploymentStatus.READY }
        val keepIds = (ready.take(keep).map { it.id } + listOfNotNull(project.activeDeploymentId)).toSet()
        for (d in all) {
            if (d.id in keepIds) continue
            if (d.status == DeploymentStatus.BUILDING) continue
            FileOps.deleteTree(paths.deployment(projectId, d.id))
            store.deleteDeployment(d.id)
        }
        // Remove dependency sets no longer referenced by any remaining deployment.
        val referenced = store.deployments(projectId).mapNotNull { it.depsKey }.toSet()
        paths.depsRoot(projectId).listFiles()?.forEach { dir ->
            if (dir.name !in referenced) FileOps.deleteTree(dir)
        }
    }

    private fun lock(projectId: String) = locks.getOrPut(projectId) { Mutex() }

    private fun log(projectId: String, depId: String, level: LogLevel, message: String, source: LogSource = LogSource.DEPLOY) {
        logs.append(projectId, depId, LogEntry(System.currentTimeMillis(), level, source, message))
    }

    private class BuildFailure(message: String) : Exception(message)

    companion object {
        const val CHECKSUMS = "CHECKSUMS.sha256"
        const val DEPS_COMPLETE = ".complete"
        const val DEFAULT_VOLUME = "data"
    }
}
