package dev.pockethost.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dev.pockethost.PocketHostApp
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.deploy.DeploymentManager
import dev.pockethost.project.ProjectManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

/**
 * DEBUG BUILDS ONLY (lives in src/debug, absent from release APKs).
 *
 * Lets lifecycle tests drive PocketHost from `adb` while the app runs normally (instrumentation
 * would kill the process when it finishes, which defeats tests of force-stop, Doze and reboot).
 * Protected by android.permission.DUMP, which the adb shell holds and ordinary apps cannot.
 *
 *   adb shell am broadcast -n dev.pockethost/.debug.DebugCommandReceiver -a dev.pockethost.debug.CMD --es cmd setup
 *   ... --es cmd status | http | cleanup
 *
 * Results are written to logcat under the tag PocketHost/Debug.
 */
class DebugCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd") ?: "status"
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                run(context, cmd)
            } catch (t: Throwable) {
                Log.e(TAG, "RESULT $cmd FAILED: ${t::class.simpleName}: ${t.message}")
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun run(context: Context, cmd: String) {
        val graph = (context.applicationContext as PocketHostApp).graph
        when (cmd) {
            "setup" -> {
                val existing = graph.store.projectByName(NAME)
                val id = existing?.id ?: (graph.projects.createFromTemplate("http-api", NAME) as ProjectManager.CreateResult.Created).project.id
                if (graph.store.project(id)!!.activeDeploymentId == null) {
                    val built = graph.deployments.build(id) as DeploymentManager.BuildResult.Ready
                    graph.deployments.activate(id, built.deployment.id)
                }
                graph.store.project(id)?.let { graph.projects.update(it.copy(autoStart = true, desiredRunning = true)) }
                graph.hosting.startOnBoot = true
                graph.hosting.enable()
                repeat(60) {
                    if (graph.supervisor.snapshot(id)?.state == WorkloadState.RUNNING) return@repeat
                    delay(500)
                }
                status(context)
            }
            "status" -> status(context)
            "http" -> {
                val id = graph.store.projectByName(NAME)?.id ?: run {
                    Log.i(TAG, "RESULT http no-project")
                    return
                }
                val dep = graph.deployments.get(graph.store.project(id)!!.activeDeploymentId!!)!!
                val port = graph.deployments.manifestOf(dep)!!.ports.first().port
                val result = runCatching {
                    val c = URL("http://127.0.0.1:$port/healthz").openConnection() as HttpURLConnection
                    c.connectTimeout = 3000; c.readTimeout = 3000
                    "${c.responseCode} ${c.inputStream.bufferedReader().readText()}"
                }.getOrElse { "error ${it::class.simpleName}: ${it.message}" }
                Log.i(TAG, "RESULT http port=$port -> $result")
            }
            "cleanup" -> {
                graph.hosting.disable("Debug cleanup")
                graph.store.projectByName(NAME)?.let { graph.projects.trash(it.id); graph.projects.purge(it.id) }
                graph.hosting.startOnBoot = false
                Log.i(TAG, "RESULT cleanup done")
            }
            else -> Log.w(TAG, "RESULT unknown command $cmd")
        }
    }

    private fun status(context: Context) {
        val graph = (context.applicationContext as PocketHostApp).graph
        val id = graph.store.projectByName(NAME)?.id
        val snap = id?.let { graph.supervisor.snapshot(it) }
        val events = graph.store.events(8).joinToString(" | ") { "${it.kind}: ${it.message}" }
        Log.i(
            TAG,
            "RESULT status hostingEnabled=${graph.hosting.enabled.value} serviceRunning=${graph.hosting.serviceRunning.value} " +
                "workload=${snap?.state} pid=${snap?.pid} restarts=${snap?.restartCount} lastError=${snap?.lastError} " +
                "recoveredOnStartup=${graph.recoveredOnStartup.size} lastExit=${graph.supervisor.lastExitReason()} events=[$events]",
        )
    }

    companion object {
        private const val TAG = "PocketHost/Debug"
        private const val NAME = "lifecycle-probe"
    }
}
