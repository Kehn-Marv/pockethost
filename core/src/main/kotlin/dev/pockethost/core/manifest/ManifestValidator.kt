package dev.pockethost.core.manifest

/**
 * Validates a decoded [Manifest] against PocketHost's rules.
 *
 * Validation is pure and returns every problem at once (rather than failing on the first), so the
 * UI can show a complete list. Errors block deployment; warnings do not.
 */
object ManifestValidator {

    private val NAME_REGEX = Regex("^[a-z0-9]([a-z0-9-]{0,38}[a-z0-9])?$")
    private val ENV_KEY_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
    private val IDENT_REGEX = Regex("^[a-z0-9][a-z0-9-]{0,30}$")
    private val KNOWN_RUNTIMES = setOf("python")

    /** The Python minor version PocketHost ships (see scripts/stage_runtime.py). */
    const val SHIPPED_PYTHON = "3.14"

    private val SHELL_SYNTAX = Regex("&&|\\|\\||[|;<>`]|\\$[A-Za-z_{(]")

    /**
     * A volume's mount path in canonical form (`./data/` becomes `data`). Deploys, imports and the
     * validator all use this, so they agree on which source folder a volume replaces. Empty means
     * the project root, which the validator rejects.
     */
    fun normalizeVolumePath(path: String): String =
        path.trim().replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")

    data class Result(val errors: List<String>, val warnings: List<String>) {
        val isValid: Boolean get() = errors.isEmpty()
    }

    fun validate(m: Manifest): Result {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        if (!NAME_REGEX.matches(m.name)) {
            errors += "name '${m.name}' must be 1-40 lowercase letters, digits or hyphens and " +
                "cannot start or end with a hyphen"
        }

        if (m.runtime !in KNOWN_RUNTIMES) {
            errors += "runtime '${m.runtime}' is not supported (supported: ${KNOWN_RUNTIMES.joinToString()})"
        }

        if (m.runtime == "python" && m.runtimeVersion != null && !m.runtimeVersion.trim().startsWith(SHIPPED_PYTHON)) {
            warnings += "runtimeVersion '${m.runtimeVersion}' is not available; PocketHost runs Python $SHIPPED_PYTHON"
        }

        if (m.entrypoint.isNullOrBlank() && m.start.isNullOrBlank()) {
            errors += "either 'entrypoint' or 'start' must be provided"
        }
        if (m.entrypoint != null && (m.entrypoint.contains("..") || m.entrypoint.startsWith("/"))) {
            errors += "entrypoint must be a path inside the project (no '..' or leading '/')"
        }
        if (m.entrypoint != null && (m.entrypoint.contains(':') || m.entrypoint.any { it.isWhitespace() })) {
            errors += "entrypoint must be a script such as main.py or a module such as app.main; use 'start' for a full command"
        }
        m.migrate?.let { cmd ->
            if (cmd.isBlank()) {
                errors += "migrate must be a command such as 'python manage.py migrate', or be left out"
            } else if (SHELL_SYNTAX.containsMatchIn(cmd)) {
                warnings += "migrate is not run through a shell, so '&&', '|', ';', '>' and \$VARIABLES are passed to the program as plain text; put several steps in one script instead"
            }
        }

        // Dependencies.
        m.dependencies.requirements?.let { req ->
            if (req.isBlank() || req.startsWith("/") || req.split('/', '\\').any { it == ".." }) {
                errors += "dependencies.requirements must be a file path inside the project (no '..' or leading '/')"
            }
        }

        // Ports.
        val portNames = mutableSetOf<String>()
        val portNumbers = mutableSetOf<Int>()
        for (p in m.ports) {
            if (!IDENT_REGEX.matches(p.name)) errors += "port name '${p.name}' is not a valid identifier"
            if (!portNames.add(p.name)) errors += "duplicate port name '${p.name}'"
            if (p.port !in 1..65535) errors += "port '${p.name}' number ${p.port} is out of range"
            if (!portNumbers.add(p.port)) errors += "port number ${p.port} is declared more than once"
            if (p.port in 1..1023) {
                warnings += "port '${p.name}' uses privileged port ${p.port}; a non-root Android app " +
                    "usually cannot bind below 1024"
            }
        }

        // Env.
        for (key in m.env.keys) {
            if (!ENV_KEY_REGEX.matches(key)) errors += "environment variable name '$key' is invalid"
        }
        for (key in m.env.keys) {
            if (key in m.secrets) {
                errors += "'$key' is declared as both an env var and a secret; choose one"
            }
        }

        // Secrets.
        val secretNames = mutableSetOf<String>()
        for (s in m.secrets) {
            if (!ENV_KEY_REGEX.matches(s)) errors += "secret name '$s' is invalid"
            if (!secretNames.add(s)) errors += "duplicate secret '$s'"
        }

        // Volumes.
        val volNames = mutableSetOf<String>()
        val volPaths = mutableSetOf<String>()
        for (v in m.volumes) {
            if (!IDENT_REGEX.matches(v.name)) errors += "volume name '${v.name}' is not a valid identifier"
            if (!volNames.add(v.name)) errors += "duplicate volume name '${v.name}'"
            if (v.path.startsWith("/") || v.path.contains("..")) {
                errors += "volume '${v.name}' path must be relative and must not contain '..'"
            }
            // The volume replaces this path in each deployment, so it must name a subdirectory.
            val normalized = normalizeVolumePath(v.path)
            if (normalized.isEmpty()) {
                errors += "volume '${v.name}' path must name a directory inside the project, not the project root"
            } else if (!volPaths.add(normalized)) {
                errors += "volume path '${v.path}' is used by more than one volume"
            }
        }

        // Health.
        with(m.health) {
            if (type != HealthType.NONE) {
                if (port == null) {
                    errors += "health check of type '${type.name.lowercase()}' requires a 'port'"
                } else if (m.ports.none { it.name == port }) {
                    errors += "health check references undefined port '$port'"
                }
                if (intervalSeconds < 1) errors += "health intervalSeconds must be at least 1"
                else if (intervalSeconds < 5) warnings += "health check interval below 5s may drain the battery"
                if (timeoutSeconds < 1) errors += "health timeoutSeconds must be at least 1"
                if (timeoutSeconds >= intervalSeconds) {
                    errors += "health timeout (${timeoutSeconds}s) must be less than interval (${intervalSeconds}s)"
                }
                if (gracePeriodSeconds < 0) errors += "health gracePeriodSeconds cannot be negative"
                if (unhealthyThreshold < 1) errors += "health unhealthyThreshold must be >= 1"
            }
        }

        // Resources.
        if (m.resources.profile != ResourceProfile.BALANCED) {
            warnings += "resources.profile is not applied per project; the resource profile chosen in Settings decides admission"
        }
        if (m.resources.memoryMb < 16) errors += "resources.memoryMb must be at least 16"
        if (m.resources.memoryMb > 2048) {
            warnings += "resources.memoryMb of ${m.resources.memoryMb} is large for a phone and may be killed under memory pressure"
        }
        if (m.resources.maxRuntimeSeconds < 0) errors += "resources.maxRuntimeSeconds cannot be negative"

        // Restart.
        if (m.restart.maxRetries < 0) errors += "restart.maxRetries cannot be negative"
        if (m.restart.backoffBaseSeconds < 0) errors += "restart.backoffBaseSeconds cannot be negative"
        if (m.restart.backoffMaxSeconds < m.restart.backoffBaseSeconds) {
            errors += "restart.backoffMaxSeconds must be >= backoffBaseSeconds"
        }

        return Result(errors, warnings)
    }
}
