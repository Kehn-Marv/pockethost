package dev.pockethost.runtime

import android.content.Context
import dev.pockethost.core.manifest.Manifest
import dev.pockethost.core.runtime.DependencyResult
import dev.pockethost.core.runtime.ExecSpec
import dev.pockethost.core.runtime.ExecutionBackend
import dev.pockethost.core.runtime.LaunchContext
import dev.pockethost.core.runtime.RuntimeDescriptor
import dev.pockethost.core.runtime.RuntimeLog
import dev.pockethost.core.runtime.RuntimeProvider
import dev.pockethost.core.runtime.RuntimeStatus
import java.io.File

/**
 * The Python [RuntimeProvider], the first concrete runtime in PocketHost's modular runtime system.
 *
 * It wraps the embedded CPython 3.14 build. Per-project dependencies are installed with pip into a
 * project-private directory and exposed through PYTHONPATH rather than a shared site-packages, so
 * projects cannot interfere with each other's packages.
 */
class PythonRuntimeProvider(
    context: Context,
    private val backend: ExecutionBackend,
) : RuntimeProvider {

    override val runtimeId: String = "python"
    override val displayName: String = "Python"

    private val appContext = context.applicationContext
    private val installation = PythonInstallation(appContext)

    @Volatile
    private var caBundle: File? = null

    @Volatile
    private var guardDir: File? = null

    private fun ca(): File? = caBundle ?: CaBundle.ensure(appContext).also { caBundle = it }

    /** Extracts the filesystem guard module from assets (refreshing it if the APK changed). */
    @Synchronized
    private fun guardDir(): File {
        guardDir?.let { return it }
        val dir = File(appContext.filesDir, "runtime/guard").apply { mkdirs() }
        val target = File(dir, "sitecustomize.py")
        val bundled = appContext.assets.open("guard/sitecustomize.py").use { it.readBytes() }
        if (!target.exists() || !target.readBytes().contentEquals(bundled)) {
            dev.pockethost.project.FileOps.writeAtomic(target, bundled)
        }
        guardDir = dir
        return dir
    }

    /**
     * Guard for a workload: PocketHost's whole private data directory is protected, except the
     * workload's own directories (read and write) and the shared runtime (read only), so one
     * project cannot change the interpreter, the CA bundle or the guard that other projects load.
     */
    private fun guardFor(context: LaunchContext): PythonEnv.FsGuard {
        val prepared = installation.ensurePrepared()
        val dataDir = File(appContext.applicationInfo.dataDir).absolutePath
        val allow = buildList {
            addAll(context.allowedPaths)
            add(context.projectWorkingDir)
            context.projectDepsDir.takeIf { it.isNotBlank() }?.let { add(it) }
            context.homeDir?.let { add(it) }
            context.tmpDir?.let { add(it) }
        }
        val readOnly = listOf(prepared.home.absolutePath, File(appContext.filesDir, "runtime").absolutePath)
        return PythonEnv.FsGuard(guardDir(), protectRoots = listOf(dataDir), allowRoots = allow, readOnlyRoots = readOnly)
    }

    override suspend fun discover(): RuntimeStatus {
        val supported = installation.isSupportedOnThisDevice()
        return RuntimeStatus(
            runtimeId = runtimeId,
            available = supported,
            installed = supported && runCatching { installation.ensurePrepared() }.isSuccess,
            version = if (supported) runCatching { installation.ensurePrepared().version }.getOrNull() else null,
            detail = if (supported) {
                "Embedded CPython for ${installation.supportedAbi()}"
            } else {
                "No embedded Python for this device's CPU (${android.os.Build.SUPPORTED_ABIS.joinToString()})"
            },
        )
    }

    override suspend fun prepare(log: RuntimeLog): RuntimeDescriptor {
        val prepared = installation.ensurePrepared()
        ca()
        log.line("Python ${prepared.version} ready (${prepared.abi})")
        return RuntimeDescriptor(
            runtimeId = runtimeId,
            version = prepared.version,
            executablePath = prepared.launcherPath,
            baseEnv = emptyMap(),
        )
    }

    override suspend fun installDependencies(context: LaunchContext, log: RuntimeLog): DependencyResult {
        val prepared = installation.ensurePrepared()
        val deps = context.manifest.dependencies
        val requirementsFile = requirementsFile(context.manifest, File(context.projectWorkingDir))
        if (deps.packages.isEmpty() && requirementsFile == null) {
            return DependencyResult.Success(emptyList())
        }

        File(context.projectDepsDir).mkdirs()
        val args = buildList {
            // -P: do not put the working directory first on sys.path, so project files cannot
            // shadow pip's own modules while it runs.
            add("-P")
            add("-m"); add("pip")
            add("install")
            add("--no-input")
            add("--disable-pip-version-check")
            add("--no-cache-dir")
            add("--target"); add(context.projectDepsDir)
            requirementsFile?.let { add("-r"); add(it.absolutePath) }
            addAll(deps.packages)
        }
        log.line("$ pip ${args.drop(3).joinToString(" ")}")

        val spec = ExecSpec(
            executablePath = prepared.launcherPath,
            args = args,
            workingDir = context.projectWorkingDir,
            env = PythonEnv.base(
                prepared = prepared,
                workingDir = context.projectWorkingDir,
                depsDir = null,
                homeDir = context.homeDir,
                tmpDir = context.tmpDir,
                forPip = true,
                caBundle = ca(),
                // Package build scripts are third-party code too.
                guard = guardFor(context),
            ),
            redirectErrorStream = true,
        )

        val handle = backend.launch(spec)
        val tail = ArrayDeque<String>()
        handle.output.collect { line ->
            log.line(line.text)
            tail.addLast(line.text)
            if (tail.size > 20) tail.removeFirst()
        }
        val code = handle.awaitExit()
        return if (code == 0) {
            DependencyResult.Success(deps.packages)
        } else {
            val unsupported = tail.filter {
                it.contains("No matching distribution") || it.contains("requires a compiler") ||
                    it.contains("Failed building wheel") || it.contains("subprocess-exited-with-error")
            }
            DependencyResult.Failure(
                reason = "pip exited with code $code" +
                    if (unsupported.isNotEmpty()) ". Some packages need native code that has no Android build." else "",
                unsupported = unsupported,
            )
        }
    }

    override fun buildExecSpec(descriptor: RuntimeDescriptor, context: LaunchContext): ExecSpec {
        val prepared = installation.ensurePrepared()
        return ExecSpec(
            executablePath = descriptor.executablePath,
            args = PythonCommand.resolve(context.manifest),
            workingDir = context.projectWorkingDir,
            env = PythonEnv.base(
                prepared = prepared,
                workingDir = context.projectWorkingDir,
                depsDir = context.projectDepsDir.takeIf { it.isNotBlank() },
                homeDir = context.homeDir,
                tmpDir = context.tmpDir,
                extra = context.resolvedEnv,
                caBundle = ca(),
                guard = guardFor(context),
            ),
            redirectErrorStream = false,
        )
    }

    /** Builds a spec for an arbitrary interpreter invocation (diagnostics and tests). */
    fun adHocSpec(args: List<String>, workingDir: File, extraEnv: Map<String, String> = emptyMap()): ExecSpec {
        val prepared = installation.ensurePrepared()
        workingDir.mkdirs()
        return ExecSpec(
            executablePath = prepared.launcherPath,
            args = args,
            workingDir = workingDir.absolutePath,
            env = PythonEnv.base(prepared, workingDir.absolutePath, depsDir = null, extra = extraEnv, caBundle = ca()),
            redirectErrorStream = false,
        )
    }

    /** A stable key for a dependency set, so deployments with identical deps share one install. */
    fun dependencyKey(manifest: Manifest, sourceDir: File): String? {
        val req = requirementsFile(manifest, sourceDir)
        if (manifest.dependencies.packages.isEmpty() && req == null) return null
        val material = buildString {
            append("python=").append(installation.ensurePrepared().version).append('\n')
            append("abi=").append(installation.supportedAbi()).append('\n')
            req?.let { append(it.readText()) }
            append('\n')
            manifest.dependencies.packages.sorted().forEach { append(it).append('\n') }
        }
        return dev.pockethost.project.FileOps.sha256(material).take(16)
    }

    private fun requirementsFile(manifest: Manifest, dir: File): File? {
        val explicit = manifest.dependencies.requirements?.let { File(dir, it) }
        val candidate = explicit ?: File(dir, "requirements.txt")
        if (!candidate.isFile) return null
        // A requirements file containing only comments and blank lines is "no dependencies".
        val meaningful = candidate.readLines().any { line ->
            val t = line.trim()
            t.isNotEmpty() && !t.startsWith("#")
        }
        return if (meaningful) candidate else null
    }
}

/**
 * Translates a manifest into the interpreter argument list.
 */
object PythonCommand {
    fun resolve(manifest: Manifest): List<String> {
        manifest.start?.takeIf { it.isNotBlank() }?.let { start ->
            val tokens = start.trim().split(Regex("\\s+"))
            return if (tokens.firstOrNull() in PYTHON_NAMES) tokens.drop(1) else tokens
        }
        val entry = manifest.entrypoint ?: error("manifest has neither start nor entrypoint")
        val head = if (entry.endsWith(".py") || entry.contains("/")) listOf(entry) else listOf("-m", entry)
        return head + manifest.args
    }

    private val PYTHON_NAMES = setOf("python", "python3", "python3.14", "py")
}
