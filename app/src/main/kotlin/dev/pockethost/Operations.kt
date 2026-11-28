package dev.pockethost

import dev.pockethost.core.dataimport.Trees
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.data.Store
import dev.pockethost.deploy.DeploymentManager
import dev.pockethost.observability.EventLog
import dev.pockethost.project.ProjectPaths
import dev.pockethost.resource.DeviceMonitor
import dev.pockethost.service.HostingController
import dev.pockethost.storage.DataImporter
import dev.pockethost.storage.DataRecords
import dev.pockethost.storage.VolumeSnapshots
import dev.pockethost.supervisor.Supervisor

/**
 * High-level user actions that span several subsystems. The UI calls these instead of reaching
 * into the supervisor and deployment manager directly, so the rules (hosting required, data
 * snapshots, migrations, automatic rollback) live in one place.
 */
class Operations(
    private val store: Store,
    private val deployments: DeploymentManager,
    private val supervisor: Supervisor,
    private val hosting: HostingController,
    private val events: EventLog,
    private val network: dev.pockethost.network.NetworkManager,
    private val snapshots: VolumeSnapshots,
    private val records: DataRecords,
    private val paths: ProjectPaths,
    private val device: DeviceMonitor,
    private val locks: ProjectLocks,
) {
    sealed interface Outcome {
        data class Ok(val message: String) : Outcome
        data class Failed(val message: String) : Outcome
        /** The action needs Hosting Mode, which is off. The UI offers to turn it on. */
        data object NeedsHosting : Outcome
    }

    /**
     * Activating a deployment can make a project exposable for the first time (LAN and Public
     * exposure need an active deployment), so listeners and the tunnel are reconciled after it.
     * A no-op while Hosting Mode is off.
     */
    private fun activate(projectId: String, deploymentId: String) {
        deployments.activate(projectId, deploymentId)
        runCatching { network.apply() }
    }

    private fun busy(projectId: String) = Outcome.Failed("Wait until ${locks.holder(projectId) ?: "the current operation"} finishes")

    /**
     * Builds and activates a new deployment.
     *
     * - If the manifest has `migrate:`, the workload is stopped, the data is snapshotted and the
     *   command runs against it with the new code. If it fails, the snapshot is restored and the
     *   previous version stays active.
     * - If the project is running, a snapshot of the data is taken first (paused, not stopped), the
     *   project restarts on the new version and is watched. If it does not become healthy,
     *   PocketHost rolls the code back automatically and offers, without forcing it, to restore the
     *   data from before the deploy.
     */
    suspend fun deploy(projectId: String): Outcome =
        locks.tryRun(projectId, "a deploy") { deployLocked(projectId) } ?: busy(projectId)

    private suspend fun deployLocked(projectId: String): Outcome {
        val project = store.project(projectId) ?: return Outcome.Failed("Project not found")
        val previous = project.activeDeploymentId?.let { deployments.get(it) }
        val wasRunning = supervisor.isActive(projectId)

        val built = deployments.build(projectId)
        if (built is DeploymentManager.BuildResult.Failed) return Outcome.Failed(built.reason)
        built as DeploymentManager.BuildResult.Ready
        val version = built.deployment.version
        val migrate = built.manifest.migrate?.takeIf { it.isNotBlank() }

        // Data snapshot before new code can change the data: before the migration if there is one,
        // otherwise before a running project restarts on the new version.
        var snapshotId: String? = null
        if (migrate != null) {
            when (val m = supervisor.withStartsHeld(projectId) { migrateLocked(projectId, built, migrate, wasRunning) }) {
                is MigrateResult.Failed -> {
                    if (wasRunning) supervisor.start(projectId, hosting.profile.value, reason = "Restarted after a failed migration")
                    return Outcome.Failed(m.message + (previous?.let { " v${it.version} is still active." } ?: ""))
                }
                is MigrateResult.Done -> snapshotId = m.snapshotId
            }
        } else if (wasRunning) {
            snapshotId = deploySnapshot(projectId, version, required = false)
        }

        activate(projectId, built.deployment.id)

        if (!wasRunning) {
            deployments.prune(projectId)
            return Outcome.Ok("v$version deployed" + if (migrate != null) "; the migration finished" else "")
        }

        val started = if (migrate != null) {
            supervisor.start(projectId, hosting.profile.value, reason = "Redeployed")
        } else {
            supervisor.restart(projectId, hosting.profile.value, reason = "Redeployed")
        }
        val window = built.manifest.health.gracePeriodSeconds * 1000L + 45_000
        val settled = if (started is Supervisor.StartResult.Refused) null else supervisor.awaitSettled(projectId, window)
        if (settled == WorkloadState.RUNNING) {
            deployments.prune(projectId)
            records.clearRestoreOffer(projectId)
            return Outcome.Ok("v$version is live")
        }

        val what = (started as? Supervisor.StartResult.Refused)?.reason ?: settled?.name?.lowercase() ?: "no response"
        snapshotId?.let { records.saveRestoreOffer(projectId, DataRecords.RestoreOffer(it, version, previous?.version, System.currentTimeMillis())) }
        val dataHint = if (snapshotId != null) " If v$version changed your data, restore it from the project's Overview tab." else ""
        if (previous == null) {
            return Outcome.Failed("v$version did not become healthy ($what). No earlier version to roll back to.$dataHint")
        }
        val reason = "Did not become healthy after deploy ($what); rolled back to v${previous.version}"
        deployments.markFailed(built.deployment.id, reason)
        activate(projectId, previous.id)
        supervisor.restart(projectId, hosting.profile.value, reason = "Automatic rollback")
        events.error(projectId, "deploy_rolled_back", "v$version: $reason" + if (snapshotId != null) "; the data from before the deploy is in snapshot $snapshotId" else "")
        return Outcome.Failed("v$version $reason.$dataHint")
    }

    private sealed interface MigrateResult {
        data class Done(val snapshotId: String) : MigrateResult
        data class Failed(val message: String) : MigrateResult
    }

    /**
     * Stops the workload, snapshots the data and runs the migration with the new code. On failure
     * the snapshot is restored before returning. Runs with starts held.
     */
    private suspend fun migrateLocked(projectId: String, built: DeploymentManager.BuildResult.Ready, migrate: String, wasRunning: Boolean): MigrateResult {
        val version = built.deployment.version
        if (wasRunning) supervisor.stop(projectId, userInitiated = false, reason = "Stopped to run the migration for v$version")
        val snapshotId = deploySnapshot(projectId, version, required = true)
        if (snapshotId == null) {
            deployments.markFailed(built.deployment.id, "Not enough free storage for the snapshot the migration needs")
            return MigrateResult.Failed("v$version was not deployed: there is not enough free storage for a snapshot of the data, which the migration needs.")
        }
        val result = supervisor.runOneOff(projectId, built.deployment, built.manifest, migrate, "migrate", MIGRATE_TIMEOUT_MS)
        if (result.succeeded) {
            events.info(projectId, "migrate_ok", "v$version: the migration finished")
            return MigrateResult.Done(snapshotId)
        }
        val restored = runCatching { snapshots.restore(projectId, snapshotId) }.isSuccess
        val reason = "Migration failed (${result.describe()})"
        deployments.markFailed(built.deployment.id, reason)
        events.error(projectId, "migrate_failed", "v$version: $reason; " + if (restored) "the data was restored from the snapshot taken before it" else "restoring snapshot $snapshotId failed")
        return MigrateResult.Failed(
            "v$version was not deployed: the migration failed (${result.describe()}). " +
                if (restored) "Your data was restored to how it was before." else "Restore the data from snapshot $snapshotId on the Overview tab.",
        )
    }

    /** Takes the pre-deploy snapshot. Returns null if there is no room for it (and it was optional). */
    private fun deploySnapshot(projectId: String, version: Int, required: Boolean): String? {
        val size = Trees.stats(paths.volumes(projectId).toPath()).bytes
        val free = device.storage().freeBytes
        if (free - DataImporter.RESERVE_BYTES < size) {
            if (!required) events.warn(projectId, "deploy_no_snapshot", "Not enough free storage for a data snapshot before deploying v$version; deployed without one")
            return null
        }
        return snapshots.create(projectId, note = "Before deploying v$version", automatic = true).id
    }

    suspend fun start(projectId: String): Outcome {
        if (!hosting.enabled.value) return Outcome.NeedsHosting
        if (!hosting.serviceRunning.value) hosting.enable()
        return when (val r = supervisor.start(projectId, hosting.profile.value)) {
            Supervisor.StartResult.Started -> Outcome.Ok("Starting")
            Supervisor.StartResult.AlreadyRunning -> Outcome.Ok("Already running")
            is Supervisor.StartResult.Refused -> Outcome.Failed(r.reason)
        }
    }

    suspend fun stop(projectId: String): Outcome {
        supervisor.stop(projectId)
        return Outcome.Ok("Stopped")
    }

    suspend fun restart(projectId: String): Outcome {
        if (!hosting.enabled.value) return Outcome.NeedsHosting
        // Same as start(): the workload must run under the foreground service, not without it.
        if (!hosting.serviceRunning.value) hosting.enable()
        return when (val r = supervisor.restart(projectId, hosting.profile.value)) {
            Supervisor.StartResult.Started, Supervisor.StartResult.AlreadyRunning -> Outcome.Ok("Restarting")
            is Supervisor.StartResult.Refused -> Outcome.Failed(r.reason)
        }
    }

    fun pause(projectId: String): Outcome =
        if (supervisor.pause(projectId)) Outcome.Ok("Paused") else Outcome.Failed("Only a running workload can be paused")

    fun resume(projectId: String): Outcome =
        if (supervisor.resume(projectId)) Outcome.Ok("Resumed") else Outcome.Failed("Workload is not paused")

    /** Makes an earlier deployment active again and restarts onto it if running. */
    suspend fun rollback(projectId: String, deploymentId: String): Outcome = locks.tryRun(projectId, "a rollback") {
        val target = deployments.get(deploymentId) ?: return@tryRun Outcome.Failed("Deployment not found")
        try {
            activate(projectId, deploymentId)
            if (supervisor.isActive(projectId)) {
                supervisor.restart(projectId, hosting.profile.value, reason = "Rolled back to v${target.version}")
            }
            events.info(projectId, "rollback", "Rolled back to v${target.version}")
            Outcome.Ok("v${target.version} is active")
        } catch (e: Exception) {
            Outcome.Failed(e.message ?: "Rollback failed")
        }
    } ?: busy(projectId)

    companion object {
        const val MIGRATE_TIMEOUT_MS = 15 * 60_000L
    }
}
