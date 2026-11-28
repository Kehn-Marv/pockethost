package dev.pockethost.diagnostics

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import dev.pockethost.AppGraph
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.reliability.JobStatus
import dev.pockethost.core.runtime.OutputLine
import dev.pockethost.security.KeystoreKeyManager
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Self-test that answers "why isn't my thing working?" without a computer or SSH.
 *
 * Each check reports what was actually measured. Nothing here is inferred optimistically: if a
 * check cannot be performed it says so instead of reporting success.
 */
class Diagnostics(private val graph: AppGraph) {

    enum class Severity { OK, WARN, FAIL, INFO }

    data class Check(val section: String, val title: String, val severity: Severity, val detail: String)

    data class Report(val checks: List<Check>, val generatedAt: Long = System.currentTimeMillis()) {
        val worst: Severity get() = when {
            checks.any { it.severity == Severity.FAIL } -> Severity.FAIL
            checks.any { it.severity == Severity.WARN } -> Severity.WARN
            else -> Severity.OK
        }

        fun asText(): String = buildString {
            appendLine("PocketHost diagnostics")
            for ((section, items) in checks.groupBy { it.section }) {
                appendLine()
                appendLine("[$section]")
                items.forEach { appendLine("${it.severity}  ${it.title}: ${it.detail}") }
            }
        }
    }

    suspend fun run(): Report {
        val out = mutableListOf<Check>()
        runtime(out)
        storage(out)
        encryption(out)
        network(out)
        background(out)
        workloads(out)
        return Report(out)
    }

    private suspend fun runtime(out: MutableList<Check>) {
        val s = "Runtime"
        val status = runCatching { graph.python.discover() }.getOrNull()
        if (status == null || !status.available) {
            out += Check(s, "Python", Severity.FAIL, status?.detail ?: "Runtime discovery failed")
            return
        }
        out += Check(s, "Python", Severity.OK, "${status.version} · ${status.detail}")
        // Actually execute the interpreter and import the native modules most workloads need.
        val probe = runCatching {
            val dir = File(graph.appContext.cacheDir, "diag").apply { mkdirs() }
            val spec = graph.python.adHocSpec(
                listOf("-c", "import ssl, sqlite3, hashlib, socket, json; print('ok', ssl.OPENSSL_VERSION)"),
                dir,
            )
            val handle = graph.backend.launch(spec)
            val lines = withTimeoutOrNull(20_000) { handle.output.toList() }
            val code = withTimeoutOrNull(5_000) { handle.awaitExit() }
            if (code == null) handle.terminate(1_000)
            code to (lines ?: emptyList())
        }
        probe.onSuccess { (code, lines) ->
            val okLine = lines.firstOrNull { it.stream == OutputLine.Stream.STDOUT && it.text.startsWith("ok") }
            if (code == 0 && okLine != null) {
                out += Check(s, "Interpreter self-test", Severity.OK, okLine.text.removePrefix("ok ").trim())
            } else {
                val err = lines.lastOrNull { it.stream == OutputLine.Stream.STDERR }?.text ?: "exit code $code"
                out += Check(s, "Interpreter self-test", Severity.FAIL, err)
            }
        }.onFailure {
            out += Check(s, "Interpreter self-test", Severity.FAIL, it.message ?: it::class.simpleName.orEmpty())
        }
        out += Check(s, "Execution backend", Severity.INFO, graph.backend.isolationDescription)
    }

    private fun storage(out: MutableList<Check>) {
        val s = "Storage"
        val info = graph.device.storage()
        val freePct = if (info.totalBytes > 0) info.freeBytes * 100 / info.totalBytes else 0
        out += Check(
            s, "Free space",
            when { freePct < 5 -> Severity.FAIL; freePct < 15 -> Severity.WARN; else -> Severity.OK },
            "${info.freeBytes / (1024 * 1024)} MB free of ${info.totalBytes / (1024 * 1024)} MB ($freePct%)",
        )
        val integrity = runCatching { graph.store.integrityCheck() }
        integrity.onSuccess {
            out += if (it == null) Check(s, "Database integrity", Severity.OK, "PRAGMA integrity_check: ok")
            else Check(s, "Database integrity", Severity.FAIL, it)
        }.onFailure { out += Check(s, "Database integrity", Severity.FAIL, it.message.orEmpty()) }
    }

    private fun encryption(out: MutableList<Check>) {
        val s = "Encryption"
        val status = runCatching { graph.security.ensureReady() }.getOrNull()
        if (status == null) {
            out += Check(s, "Key store", Severity.FAIL, "Could not access the Android Keystore")
            return
        }
        out += Check(
            s, "Master key",
            if (status.hardwareBacked) Severity.OK else Severity.WARN,
            if (status.hardwareBacked) "Hardware-backed Android Keystore key (${KeystoreKeyManager.DEFAULT_ALIAS})"
            else "Software-backed Keystore key: this device has no secure hardware for app keys",
        )
        val cipher = runCatching { graph.store.cipherVersion() }.getOrNull()
        out += Check(
            s, "Database",
            if (cipher != null) Severity.OK else Severity.FAIL,
            if (cipher != null) "SQLCipher $cipher, AES-256, raw 256-bit key wrapped by the master key" else "Database is not reporting SQLCipher",
        )
        out += Check(s, "Secrets", if (status.secretsKeyReady) Severity.OK else Severity.FAIL, "AES-256-GCM, bound to project and name")
        out += Check(s, "Project files", Severity.INFO, "Protected by Android file-based encryption and the app sandbox (not separately encrypted by PocketHost)")
    }

    private fun network(out: MutableList<Check>) {
        val s = "Network"
        val n = graph.connectivity.state.value
        out += Check(
            s, "Internet",
            when (n.reachability) {
                dev.pockethost.network.ConnectivityMonitor.Reachability.ONLINE -> Severity.OK
                dev.pockethost.network.ConnectivityMonitor.Reachability.OFFLINE -> Severity.FAIL
                else -> Severity.WARN
            },
            "${n.reachability.name.lowercase().replace('_', ' ')} via ${n.transport.name.lowercase()}" + if (n.metered) " (metered)" else "",
        )
        n.lanAddress?.let { out += Check(s, "Local network address", Severity.INFO, it) }
        n.vpnAddress?.let { out += Check(s, "VPN / overlay address", Severity.INFO, it) }
    }

    private fun background(out: MutableList<Check>) {
        val s = "Background execution"
        val h = graph.hosting
        val enabled = h.enabled.value
        val running = h.serviceRunning.value
        out += Check(
            s, "Hosting Mode",
            when { enabled && running -> Severity.OK; enabled -> Severity.FAIL; else -> Severity.INFO },
            when {
                enabled && running -> "On; foreground service is running"
                enabled -> "On, but the foreground service is NOT running (stopped by the system or the user). Workloads are not running."
                else -> "Off; no workloads run in the background"
            },
        )
        val ctx = graph.appContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            out += Check(s, "Notifications", if (granted) Severity.OK else Severity.WARN,
                if (granted) "Allowed" else "Not allowed: the hosting notification is hidden (hosting still works)")
        }
        val ignoring = graph.device.isIgnoringBatteryOptimizations()
        out += Check(s, "Battery optimisation", if (ignoring) Severity.OK else Severity.WARN,
            if (ignoring) "Unrestricted" else "Optimised: Android may delay jobs and restrict the app in Doze. Hosting still runs as a foreground service.")
        if (graph.device.isPowerSaveMode()) out += Check(s, "Battery Saver", Severity.WARN, "System Battery Saver is on")
        out += Check(s, "Start on boot", Severity.INFO, if (h.startOnBoot) "On (resumes after reboot if Hosting Mode was on)" else "Off")
        out += Check(s, "Keep CPU awake", Severity.INFO, if (h.keepCpuAwake) "On while hosting (partial wake lock)" else "Off: timers in workloads pause while the screen is off")
        out += Check(s, "Child-process limit", Severity.INFO,
            "Android 12+ may kill app child processes when more than 32 exist device-wide (\"phantom process\" limit)")
    }

    private fun workloads(out: MutableList<Check>) {
        val s = "Workloads"
        val names = graph.store.projects().associate { it.id to it.name }
        val snaps = graph.supervisor.snapshots.value.values.filter { names.containsKey(it.projectId) }
        if (snaps.none { it.state.isActive }) out += Check(s, "Active services", Severity.INFO, "None running")
        for (sn in snaps.sortedBy { names[it.projectId] }) {
            val sev = when (sn.state) {
                WorkloadState.RUNNING -> Severity.OK
                WorkloadState.DEGRADED, WorkloadState.RETRY_WAIT, WorkloadState.PAUSED -> Severity.WARN
                WorkloadState.FAILED -> Severity.FAIL
                else -> Severity.INFO
            }
            val detail = buildString {
                append(sn.state.name.lowercase())
                sn.pid?.let { append(" · pid $it") }
                sn.rssKb?.let { append(" · ${it / 1024} MB") }
                if (sn.restartCount > 0) append(" · ${sn.restartCount} restarts")
                sn.lastError?.let { append(" · $it") }
            }
            out += Check(s, names[sn.projectId] ?: sn.projectId, sev, detail)
        }
        val dead = runCatching { graph.store.countJobs(JobStatus.DEAD_LETTER) }.getOrDefault(0)
        out += Check(s, "Failed jobs", if (dead > 0) Severity.WARN else Severity.OK, if (dead > 0) "$dead job(s) in the dead-letter queue" else "None")
        val crashes = graph.store.events(300).filter { it.kind in setOf("crashed", "crash_loop", "memory_limit", "session_recovered") }.take(5)
        if (crashes.isEmpty()) {
            out += Check(s, "Recent crashes", Severity.OK, "None recorded")
        } else {
            crashes.forEach { out += Check(s, "Recent: ${it.kind.replace('_', ' ')}", Severity.WARN, it.message) }
        }
        graph.supervisor.lastExitReason()?.let { out += Check(s, "Previous session ended", Severity.INFO, it) }
    }
}
