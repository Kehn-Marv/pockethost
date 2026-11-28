package dev.pockethost.core.manifest

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The deployment manifest, `pockethost.yaml`, kept deliberately small.
 *
 * A manifest describes how to run one project. Secrets are referenced by name only; their values
 * live in the encrypted secret store and never appear here, so a manifest is safe to export, share,
 * and commit to source control.
 */
@Serializable
data class Manifest(
    val name: String,
    val runtime: String = "python",
    @SerialName("runtimeVersion") val runtimeVersion: String? = null,
    /** Script or module to run, e.g. `main.py` (run as a file) or `app.main` (run with `-m`). */
    val entrypoint: String? = null,
    /** Explicit start command. If absent, one is derived from [entrypoint]. */
    val start: String? = null,
    /**
     * Optional one-off command, such as `python manage.py migrate`, run against the project's data
     * on every deploy, after a snapshot of the data and before the new version starts. If it fails,
     * PocketHost restores the snapshot and keeps the previous version. Not run through a shell.
     */
    val migrate: String? = null,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    /** Names of secrets this project expects to be injected as environment variables. */
    val secrets: List<String> = emptyList(),
    val dependencies: Dependencies = Dependencies(),
    val ports: List<PortSpec> = emptyList(),
    val volumes: List<VolumeSpec> = emptyList(),
    val health: HealthSpec = HealthSpec(),
    val resources: ResourceSpec = ResourceSpec(),
    val restart: RestartSpec = RestartSpec(),
)

@Serializable
data class Dependencies(
    /** Path to a requirements file relative to the project root (Python: requirements.txt). */
    val requirements: String? = null,
    /** Inline dependency specifiers, applied in addition to [requirements]. */
    val packages: List<String> = emptyList(),
)

@Serializable
data class PortSpec(
    val name: String,
    /** The loopback port the application listens on inside the device. */
    val port: Int,
)

@Serializable
data class VolumeSpec(
    val name: String,
    /** Mount path relative to the project working directory. */
    val path: String,
)

@Serializable
enum class HealthType {
    @SerialName("none") NONE,
    @SerialName("http") HTTP,
    @SerialName("tcp") TCP,
}

@Serializable
data class HealthSpec(
    val type: HealthType = HealthType.NONE,
    val path: String = "/",
    /** Name of the port (from [Manifest.ports]) to probe. */
    val port: String? = null,
    val intervalSeconds: Int = 30,
    val timeoutSeconds: Int = 5,
    /**
     * Extra start-up allowance. Probing starts as soon as the process launches; the workload has
     * this long plus 30 seconds to pass its first check before it is marked degraded.
     */
    val gracePeriodSeconds: Int = 15,
    /** Consecutive failures before the workload is marked degraded. */
    val unhealthyThreshold: Int = 3,
)

@Serializable
enum class ResourceProfile {
    @SerialName("battery_saver") BATTERY_SAVER,
    @SerialName("balanced") BALANCED,
    @SerialName("performance") PERFORMANCE,
}

@Serializable
data class ResourceSpec(
    /**
     * Resident memory limit. Enforced by sampling the main process's RSS every 10 seconds and
     * terminating it after 3 consecutive samples over the limit; not a kernel-enforced cap.
     */
    val memoryMb: Int = 256,
    /** Accepted for forward compatibility but not applied: the profile chosen in Settings decides admission. */
    val profile: ResourceProfile = ResourceProfile.BALANCED,
    /** Wall-clock limit for each process start, 0 = unlimited. The restart policy decides what follows. */
    val maxRuntimeSeconds: Int = 0,
)

@Serializable
enum class RestartPolicyKind {
    @SerialName("never") NEVER,
    @SerialName("on-failure") ON_FAILURE,
    @SerialName("always") ALWAYS,
}

@Serializable
data class RestartSpec(
    val policy: RestartPolicyKind = RestartPolicyKind.ON_FAILURE,
    val maxRetries: Int = 10,
    val backoffBaseSeconds: Int = 2,
    val backoffMaxSeconds: Int = 300,
)
