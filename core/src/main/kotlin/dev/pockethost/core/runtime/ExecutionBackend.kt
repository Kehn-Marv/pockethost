package dev.pockethost.core.runtime

import kotlinx.coroutines.flow.Flow

/**
 * POSIX signals the supervisor may deliver to a workload process.
 */
enum class PosixSignal(val number: Int) {
    SIGHUP(1),
    SIGINT(2),
    SIGKILL(9),
    SIGTERM(15),
    // Linux numbering on arm64 and x86_64 (the only ABIs PocketHost ships).
    SIGCONT(18),
    SIGSTOP(19),
}

/**
 * Everything needed to launch one process.
 *
 * The backend treats [executablePath] as an opaque program to run; for the Python runtime it is the
 * native launcher that execs the interpreter. The environment is the complete, final environment
 * (PocketHost does not merge with its own), which is how per-project isolation of configuration is
 * enforced.
 */
data class ExecSpec(
    val executablePath: String,
    val args: List<String>,
    val workingDir: String,
    val env: Map<String, String>,
    /** When true, stderr is merged into stdout. */
    val redirectErrorStream: Boolean = false,
)

/**
 * A line of process output tagged by source stream.
 */
data class OutputLine(val stream: Stream, val text: String, val epochMillis: Long) {
    enum class Stream { STDOUT, STDERR }
}

/**
 * A handle to a running process.
 *
 * Implementations must guarantee that [exitCode] completes exactly once, and that [output] finishes
 * after the process exits so collectors terminate cleanly.
 */
interface ProcessHandle {
    val pid: Long
    val isAlive: Boolean

    /**
     * Stream of output lines, intended to be collected exactly once (by the supervisor, which
     * persists it to the log store that the UI then reads). Completes after the process exits and
     * both streams drain, so a collector terminates cleanly.
     */
    val output: Flow<OutputLine>

    /** Suspends until the process exits and returns its exit code. */
    suspend fun awaitExit(): Int

    /** Best-effort delivery of [signal]; returns false if the process was already gone. */
    fun signal(signal: PosixSignal): Boolean

    /** Convenience for a graceful stop (SIGTERM) followed by SIGKILL after [graceMillis]. */
    suspend fun terminate(graceMillis: Long = 10_000)
}

/**
 * A mechanism for running processes. This is the primary isolation/execution seam.
 *
 * The default Android implementation is a native fork/exec backend. Future backends (isolated
 * services, or the Android Virtualization Framework on capable devices) can be added without
 * touching the supervisor, which depends only on this interface.
 */
interface ExecutionBackend {
    val id: String

    /** Human-readable description of the isolation this backend actually provides. */
    val isolationDescription: String

    fun isAvailable(): Boolean

    suspend fun launch(spec: ExecSpec): ProcessHandle
}
