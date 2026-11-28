package dev.pockethost.runtime

import java.io.File

/**
 * Builds the environment for an interpreter invocation.
 *
 * Critical runtime variables (interpreter home, native library path) are asserted last so a
 * project's own environment can never break the runtime, while PYTHONPATH is merged so a project
 * can still add import locations on top of its private dependency directory.
 */
object PythonEnv {

    /** Variables a project is not allowed to override because they would break the interpreter. */
    private val RESERVED = setOf(
        "PYTHONHOME", "LD_LIBRARY_PATH", "POCKETHOST_LIBPYTHON",
        "POCKETHOST_FS_PROTECT", "POCKETHOST_FS_ALLOW", "POCKETHOST_FS_READONLY",
    )

    /**
     * Filesystem guard configuration. When set, the guard's `sitecustomize.py` is placed first on
     * the module path and blocks file access inside [protectRoots], except full access under
     * [allowRoots] and read-only access under [readOnlyRoots].
     */
    data class FsGuard(
        val guardDir: File,
        val protectRoots: List<String>,
        val allowRoots: List<String>,
        val readOnlyRoots: List<String> = emptyList(),
    )

    fun base(
        prepared: PythonInstallation.Prepared,
        workingDir: String,
        depsDir: String?,
        homeDir: String? = null,
        tmpDir: String? = null,
        extra: Map<String, String> = emptyMap(),
        forPip: Boolean = false,
        caBundle: File? = null,
        guard: FsGuard? = null,
    ): Map<String, String> {
        val env = LinkedHashMap<String, String>()

        // Module search path: project deps, then the working directory. For pip, the bundled pip
        // wheel goes first so `-m pip` works without a separate install step and a project file
        // or folder named "pip" cannot shadow it.
        val pathParts = mutableListOf<String>()
        if (forPip) {
            pipWheel(prepared)?.let { pathParts += it.absolutePath }
        }
        depsDir?.let { pathParts += it }
        pathParts += workingDir

        val home = homeDir ?: workingDir
        val tmp = tmpDir ?: File(home, ".tmp").absolutePath
        File(home).mkdirs()
        File(tmp).mkdirs()

        env["PYTHONUNBUFFERED"] = "1"
        env["PYTHONUTF8"] = "1"
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        env["PYTHONNOUSERSITE"] = "1"
        env["LANG"] = "C.UTF-8"
        env["LC_ALL"] = "C.UTF-8"
        env["HOME"] = home
        env["TMPDIR"] = tmp
        env["PATH"] = "/system/bin"
        // Android keeps its CA store in a layout OpenSSL cannot index directly, so PocketHost
        // exports the device's trusted certificates to a PEM bundle and points OpenSSL at it.
        caBundle?.takeIf { it.exists() }?.let {
            env["SSL_CERT_FILE"] = it.absolutePath
            env["REQUESTS_CA_BUNDLE"] = it.absolutePath
            env["PIP_CERT"] = it.absolutePath
        }

        // Project-provided environment (including secret values) layered on top.
        for ((k, v) in extra) {
            if (k in RESERVED) continue
            if (k == "PYTHONPATH") {
                pathParts.add(0, v)
            } else {
                env[k] = v
            }
        }

        if (guard != null) {
            // The guard must load first so a project's own sitecustomize cannot pre-empt it.
            pathParts.add(0, guard.guardDir.absolutePath)
            env["POCKETHOST_FS_PROTECT"] = guard.protectRoots.joinToString(File.pathSeparator)
            env["POCKETHOST_FS_ALLOW"] = guard.allowRoots.joinToString(File.pathSeparator)
            env["POCKETHOST_FS_READONLY"] = guard.readOnlyRoots.joinToString(File.pathSeparator)
        }

        env["PYTHONPATH"] = pathParts.joinToString(File.pathSeparator)
        // Reserved, non-overridable, asserted last.
        env["PYTHONHOME"] = prepared.home.absolutePath
        env["LD_LIBRARY_PATH"] = prepared.nativeLibraryDir
        return env
    }

    /** Locates the bundled pip wheel inside the extracted stdlib, if present. */
    fun pipWheel(prepared: PythonInstallation.Prepared): File? {
        val bundled = File(prepared.home, "lib/python${prepared.minor}/ensurepip/_bundled")
        if (!bundled.isDirectory) return null
        return bundled.listFiles { _, name -> name.startsWith("pip-") && name.endsWith(".whl") }
            ?.firstOrNull()
    }
}
