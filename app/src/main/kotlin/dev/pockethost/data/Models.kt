package dev.pockethost.data

import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.log.LogLevel

enum class SourceKind { BLANK, TEMPLATE, ZIP, FOLDER, GIT }

/** How far a project's service is exposed. LOCAL is loopback-only and the default. */
enum class Exposure { LOCAL, LAN, PUBLIC }

data class Project(
    val id: String,
    val name: String,
    val runtime: String,
    val sourceKind: SourceKind,
    val sourceRef: String?,
    val activeDeploymentId: String?,
    /** What the user last asked for. Used to restore workloads after a restart of PocketHost. */
    val desiredRunning: Boolean,
    /** Start automatically whenever Hosting Mode starts (including after boot, if enabled). */
    val autoStart: Boolean,
    val exposure: Exposure,
    val gatewayPort: Int?,
    val createdAt: Long,
    val updatedAt: Long,
    /** Non-null when the project is in the trash (soft-deleted). */
    val deletedAt: Long?,
)

enum class DeploymentStatus { BUILDING, READY, FAILED, INTERRUPTED }

data class Deployment(
    val id: String,
    val projectId: String,
    val version: Int,
    val status: DeploymentStatus,
    val manifestYaml: String,
    val sourceChecksum: String?,
    val depsKey: String?,
    val message: String?,
    val createdAt: Long,
    val finishedAt: Long?,
)

data class WorkloadRow(
    val projectId: String,
    val state: WorkloadState,
    val pid: Long?,
    val deploymentId: String?,
    val restartCount: Int,
    val lastExitCode: Int?,
    val lastError: String?,
    val startedAt: Long?,
    val updatedAt: Long,
    /** Identifies the PocketHost process that owned this workload, for crash reconciliation. */
    val epoch: String?,
)

data class EventRecord(
    val id: Long,
    val projectId: String?,
    val at: Long,
    val level: LogLevel,
    val kind: String,
    val message: String,
)

data class StoredLog(
    val id: Long,
    val projectId: String,
    val deploymentId: String?,
    val at: Long,
    val level: LogLevel,
    val source: dev.pockethost.core.log.LogSource,
    val message: String,
)

data class EnvVar(val name: String, val value: String)

/**
 * One Telegram bot of a project. A project may run several at once.
 */
data class TelegramBot(
    val projectId: String,
    /** Stable id within the project: the bot's lowercased Telegram username, or "default" for a bot
     *  carried over from the single-bot schema. */
    val botId: String,
    /** The bot's @username as reported by getMe, if known. */
    val username: String?,
    val enabled: Boolean,
    /** Path on the workload's HTTP port that receives this bot's updates, e.g. `/telegram/mybot`. */
    val deliveryPath: String,
    val offset: Long,
    val status: String,
    val statusDetail: String?,
    val updatedAt: Long,
)
