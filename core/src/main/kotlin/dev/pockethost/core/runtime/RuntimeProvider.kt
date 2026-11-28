package dev.pockethost.core.runtime

import dev.pockethost.core.manifest.Manifest

/**
 * Availability of a runtime on this device.
 */
data class RuntimeStatus(
    val runtimeId: String,
    val available: Boolean,
    val installed: Boolean,
    val version: String?,
    val detail: String? = null,
)

/**
 * A prepared, ready-to-run runtime on disk.
 */
data class RuntimeDescriptor(
    val runtimeId: String,
    val version: String,
    /** Absolute path to the launcher/executable the [ExecutionBackend] will run. */
    val executablePath: String,
    /** Environment the runtime needs (interpreter home, library path). */
    val baseEnv: Map<String, String>,
)

/**
 * Context for building a launch specification for one project.
 */
data class LaunchContext(
    val manifest: Manifest,
    val projectWorkingDir: String,
    /** Directory where per-project dependencies are installed (added to the module path). */
    val projectDepsDir: String,
    /** Fully resolved environment: manifest env + injected secret values. */
    val resolvedEnv: Map<String, String>,
    /** Persistent `$HOME` for the workload. Defaults to the working directory. */
    val homeDir: String? = null,
    /** Scratch `$TMPDIR` for the workload. Defaults to a `.tmp` directory under [homeDir]. */
    val tmpDir: String? = null,
    /**
     * Directories this workload may access inside the host's private storage. Everything else in
     * the host's private storage is refused by the runtime's filesystem guard, where supported.
     */
    val allowedPaths: List<String> = emptyList(),
)

/**
 * Progress callback for long-running preparation and dependency installation.
 */
fun interface RuntimeLog {
    fun line(text: String)
}

sealed interface DependencyResult {
    data class Success(val installed: List<String>) : DependencyResult
    data class Failure(val reason: String, val unsupported: List<String> = emptyList()) : DependencyResult
}

/**
 * Manages one language runtime: discovery, preparation, dependency installation, and translating a
 * project into an [ExecSpec]. This is the runtime-modularity seam described in the architecture.
 *
 * Implementations live in the Android layer because preparation is platform-specific (extracting
 * native assets, resolving the ABI), but the interface is pure so the orchestration layer and tests
 * can depend on it without Android.
 */
interface RuntimeProvider {
    val runtimeId: String
    val displayName: String

    /** Whether this runtime can run on the current device/ABI at all. */
    suspend fun discover(): RuntimeStatus

    /** Install or extract the runtime if needed; returns a ready descriptor. */
    suspend fun prepare(log: RuntimeLog = RuntimeLog { }): RuntimeDescriptor

    /** Install the project's declared dependencies into its private deps directory. */
    suspend fun installDependencies(context: LaunchContext, log: RuntimeLog = RuntimeLog { }): DependencyResult

    /** Build the command line and environment used to start the project. */
    fun buildExecSpec(descriptor: RuntimeDescriptor, context: LaunchContext): ExecSpec
}
