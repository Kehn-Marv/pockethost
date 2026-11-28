package dev.pockethost.runtime

import android.util.Log
import dev.pockethost.core.runtime.ExecSpec
import dev.pockethost.core.runtime.ExecutionBackend
import dev.pockethost.core.runtime.OutputLine
import dev.pockethost.core.runtime.PosixSignal
import dev.pockethost.core.runtime.ProcessHandle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.util.UUID

/**
 * Executes workloads as real child processes via [ProcessBuilder].
 *
 * This is the default, root-free execution backend. Each launch is a genuine OS process with its
 * own PID, stdin/stdout/stderr pipes, exit code, and signal handling, which is what makes real
 * supervision (independent restart, graceful SIGTERM, SIGSTOP pause, crash isolation) possible. It
 * runs under the app's Linux UID, so the isolation it provides is per-process and per-directory,
 * not a security sandbox between projects; that distinction is stated honestly in the docs.
 */
class NativeProcessBackend(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Directory for transient pidfiles. When null, PIDs come only from the Process API. */
    private val runDir: File? = null,
) : ExecutionBackend {

    override val id: String = "native-process"

    override val isolationDescription: String =
        "Separate OS process per workload (own PID, pipes, working directory and environment), " +
            "running under the app's single Linux UID. Not a security sandbox between projects."

    override fun isAvailable(): Boolean = true

    override suspend fun launch(spec: ExecSpec): ProcessHandle {
        val builder = ProcessBuilder(buildList {
            add(spec.executablePath)
            addAll(spec.args)
        })
        builder.directory(File(spec.workingDir))
        builder.redirectErrorStream(spec.redirectErrorStream)

        val pidFile = runDir?.let { dir ->
            dir.mkdirs()
            File(dir, "${UUID.randomUUID()}.pid")
        }

        // Replace the environment entirely with the caller's resolved environment so a workload
        // never inherits PocketHost's own process environment.
        val env = builder.environment()
        env.clear()
        env.putAll(spec.env)
        pidFile?.let { env["POCKETHOST_PIDFILE"] = it.absolutePath }
        // Ask the launcher to lead a process group (it removes the variable before Python
        // starts, so only this top-level process creates one).
        env["POCKETHOST_PROCESS_GROUP"] = "1"

        val process = withContext(Dispatchers.IO) { builder.start() }
        val pid = withContext(Dispatchers.IO) { resolvePid(process, pidFile) }
        if (pid <= 0) Log.w(TAG, "could not determine child PID; pause/resume will be unavailable")
        return NativeProcessHandle(process, pid, spec.redirectErrorStream, scope)
    }

    /**
     * Determines the child's PID. Order: the Process API (works where implemented), the platform
     * Process#toString() ("Process[pid=N, ...]" on Android), then the launcher's pidfile.
     */
    private suspend fun resolvePid(process: Process, pidFile: File?): Long {
        runCatching { Process::class.java.getMethod("pid").invoke(process) as Long }
            .getOrNull()?.takeIf { it > 0 }?.let { pidFile?.delete(); return it }

        PID_IN_TOSTRING.find(process.toString())?.groupValues?.get(1)?.toLongOrNull()
            ?.takeIf { it > 0 }?.let { pidFile?.delete(); return it }

        if (pidFile != null) {
            // The launcher writes the file before loading Python, so this is fast in practice.
            repeat(150) {
                if (pidFile.exists()) {
                    val v = runCatching { pidFile.readText().trim().toLong() }.getOrNull()
                    pidFile.delete()
                    if (v != null && v > 0) return v
                }
                if (!process.isAlive) return -1
                delay(20)
            }
        }
        return -1
    }

    companion object {
        private const val TAG = "PocketHost/Exec"
        private val PID_IN_TOSTRING = Regex("""pid=(\d+)""")
    }
}

private class NativeProcessHandle(
    private val process: Process,
    override val pid: Long,
    redirectErrorStream: Boolean,
    scope: CoroutineScope,
) : ProcessHandle {

    override val isAlive: Boolean get() = process.isAlive

    private val channel = Channel<OutputLine>(capacity = 256)

    init {
        val readers = mutableListOf<Job>()
        readers += scope.launch(Dispatchers.IO) { pump(process.inputStream, OutputLine.Stream.STDOUT) }
        if (!redirectErrorStream) {
            readers += scope.launch(Dispatchers.IO) { pump(process.errorStream, OutputLine.Stream.STDERR) }
        }
        // Close the output channel only after both pipes are drained (they close when the process exits).
        scope.launch(Dispatchers.IO) {
            readers.forEach { it.join() }
            channel.close()
        }
    }

    private suspend fun pump(stream: InputStream, which: OutputLine.Stream) {
        try {
            stream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    channel.send(OutputLine(which, line, System.currentTimeMillis()))
                }
            }
        } catch (_: Exception) {
            // Stream closed because the process exited; nothing to do.
        }
    }

    override val output: Flow<OutputLine> = channel.receiveAsFlow()

    override suspend fun awaitExit(): Int = withContext(Dispatchers.IO) {
        val code = process.waitFor()
        // Supervision covers the whole process group: when the main process ends, anything it
        // left running (a forgotten subprocess still holding the port, say) is stopped too.
        killGroup(PosixSignal.SIGKILL)
        code
    }

    override fun signal(signal: PosixSignal): Boolean {
        if (!process.isAlive) return false
        if (pid > 0) {
            // The launcher leads its own process group (pgid == pid), so signal the group: the
            // workload's child processes are stopped, paused and resumed together with it.
            if (killGroup(signal)) return true
            // android.os.Process.sendSignal delivers a real POSIX signal to a process we own.
            return runCatching { android.os.Process.sendSignal(pid.toInt(), signal.number); true }.getOrDefault(false)
        }
        // Without a PID only termination is possible, through the Process API. Anything else
        // (notably SIGSTOP/SIGCONT) must fail rather than be silently turned into a kill.
        return when (signal) {
            PosixSignal.SIGKILL -> { process.destroyForcibly(); true }
            PosixSignal.SIGTERM -> { process.destroy(); true }
            else -> false
        }
    }

    /**
     * Sends [signal] to the process group led by [pid]. Returns false if there is no such group
     * (the launcher could not create it, or every member has exited).
     */
    private fun killGroup(signal: PosixSignal): Boolean {
        if (pid <= 0) return false
        return try {
            android.system.Os.kill(-pid.toInt(), signal.number)
            true
        } catch (_: android.system.ErrnoException) {
            false
        }
    }

    override suspend fun terminate(graceMillis: Long) {
        if (!process.isAlive) {
            killGroup(PosixSignal.SIGKILL)
            return
        }
        signal(PosixSignal.SIGTERM)
        val deadline = System.currentTimeMillis() + graceMillis
        while (process.isAlive && System.currentTimeMillis() < deadline) {
            delay(50)
        }
        if (process.isAlive) {
            signal(PosixSignal.SIGKILL)
            if (process.isAlive) process.destroyForcibly()
        }
        // Children that ignored SIGTERM, or outlived the main process, go with it.
        killGroup(PosixSignal.SIGKILL)
    }
}
