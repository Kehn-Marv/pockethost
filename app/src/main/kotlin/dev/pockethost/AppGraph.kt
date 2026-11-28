package dev.pockethost

import android.content.Context
import android.util.Log
import dev.pockethost.data.PocketDatabase
import dev.pockethost.data.Store
import dev.pockethost.deploy.DeploymentManager
import dev.pockethost.jobs.Jobs
import dev.pockethost.network.ConnectivityMonitor
import dev.pockethost.network.NetworkManager
import dev.pockethost.observability.EventLog
import dev.pockethost.observability.LogStore
import dev.pockethost.project.GitImporter
import dev.pockethost.project.ProjectManager
import dev.pockethost.project.ProjectPaths
import dev.pockethost.resource.DeviceMonitor
import dev.pockethost.runtime.NativeProcessBackend
import dev.pockethost.runtime.PythonRuntimeProvider
import dev.pockethost.security.SecretStore
import dev.pockethost.security.SecurityManager
import dev.pockethost.security.SystemSecrets
import dev.pockethost.service.HostingController
import dev.pockethost.storage.BackupManager
import dev.pockethost.storage.DataImporter
import dev.pockethost.storage.DataRecords
import dev.pockethost.storage.SqliteChecker
import dev.pockethost.storage.VolumeSnapshots
import dev.pockethost.supervisor.Supervisor
import dev.pockethost.telegram.TelegramManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * Composition root: constructs every subsystem once and wires them through their interfaces.
 *
 * Construction opens the encrypted database (unwrapping its key through the Keystore), so the graph
 * is created off the main thread. Crash recovery runs here, before any workload can start.
 */
class AppGraph(context: Context) {
    val appContext: Context = context.applicationContext

    private val errors = CoroutineExceptionHandler { _, t -> Log.e(TAG, "uncaught coroutine failure", t) }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + errors)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + errors)

    val security = SecurityManager(appContext)
    val database = PocketDatabase(appContext, security.databaseKey())
    val store = Store(database)
    val events = EventLog(store)
    val logs = LogStore(store, ioScope)
    val paths = ProjectPaths(appContext)
    val secrets = SecretStore(store, { security.secretsAead() })
    val systemSecrets = SystemSecrets(store, { security.secretsAead() })
    val backend = NativeProcessBackend(ioScope, runDir = File(appContext.cacheDir, "run"))
    val python = PythonRuntimeProvider(appContext, backend)
    val device = DeviceMonitor(appContext)
    val connectivity = ConnectivityMonitor(appContext)
    val projects = ProjectManager(store, paths, secrets, events)
    val deployments = DeploymentManager(store, paths, projects, python, logs, events)
    val supervisor = Supervisor(appContext, store, paths, deployments, python, backend, secrets, logs, events, device, scope)
    val jobs = Jobs(appContext, store, events, connectivity, ioScope)
    val telegram = TelegramManager(store, secrets, deployments, jobs, events, connectivity, ioScope)
    val network = NetworkManager(store, secrets, systemSecrets, deployments, supervisor, connectivity, events, ioScope)
    val backups = BackupManager(store, paths, projects, secrets, events)
    val snapshots = VolumeSnapshots(paths, supervisor, events)
    val git = GitImporter(File(appContext.cacheDir, "downloads"))
    val hosting = HostingController(appContext, store, supervisor, connectivity, events, network, telegram, jobs)
    val locks = ProjectLocks()
    val dataRecords = DataRecords(store)
    val dataImports = DataImporter(
        appContext, store, paths, projects, deployments, supervisor, snapshots,
        SqliteChecker(python, backend), device, events, locks, hosting, dataRecords, ioScope,
        downloadsDir = File(appContext.cacheDir, "downloads"),
    )
    val operations = Operations(store, deployments, supervisor, hosting, events, network, snapshots, dataRecords, paths, device, locks)

    /** Projects whose workloads were found orphaned or stale at startup. */
    val recoveredOnStartup: List<String>

    /** Projects whose data switch (import or restore) was interrupted and repaired at startup. */
    val dataRepairedOnStartup: List<String>

    init {
        security.ensureReady()
        telegram.registerJobs()
        // Before anything can start a workload or create an empty volume directory.
        dataRepairedOnStartup = dataImports.recoverInterrupted()
        deployments.reconcileInterrupted()
        recoveredOnStartup = supervisor.reconcileAfterRestart()
        jobs.recoverIfNeeded()
        runCatching { projects.purgeExpired() }
        runCatching { telegram.pruneProcessed() }
        connectivity.start()
        // The job queue runs whenever the process is alive; WorkManager covers the rest.
        jobs.start()
    }

    companion object {
        private const val TAG = "PocketHost/Graph"
    }
}
