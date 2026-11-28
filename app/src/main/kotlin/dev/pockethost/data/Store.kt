package dev.pockethost.data

import android.database.Cursor
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.log.LogEntry
import dev.pockethost.core.log.LogLevel
import dev.pockethost.core.log.LogSource
import dev.pockethost.core.reliability.FailureCategory
import dev.pockethost.core.reliability.JobRecord
import dev.pockethost.core.reliability.JobStatus
import net.zetetic.database.sqlcipher.SQLiteDatabase

/**
 * Typed access to the encrypted database. Every multi-row change that must be atomic goes through
 * [tx]. Reads return immutable snapshots; observers are notified through [ChangeBus] by callers.
 */
class Store(private val helper: PocketDatabase) {

    private val db: SQLiteDatabase get() = helper.writableDatabase

    /**
     * Every read goes through here. SQLCipher's `rawQuery(String, Object...)` is a Java varargs
     * method; passing a Kotlin array without the spread operator would bind the array itself as a
     * single argument (silently wrong results, or a crash for parameterless queries).
     */
    private fun q(sql: String, args: Array<Any?>): Cursor = db.rawQuery(sql, *args)

    fun <T> tx(block: (SQLiteDatabase) -> T): T {
        val d = db
        d.beginTransaction()
        try {
            val r = block(d)
            d.setTransactionSuccessful()
            return r
        } finally {
            d.endTransaction()
        }
    }

    // region projects

    fun insertProject(p: Project) {
        db.execSQL(
            """INSERT INTO projects(id,name,runtime,source_kind,source_ref,active_deployment_id,desired_running,
               auto_start,exposure,gateway_port,created_at,updated_at,deleted_at)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            arrayOf<Any?>(
                p.id, p.name, p.runtime, p.sourceKind.name, p.sourceRef, p.activeDeploymentId,
                p.desiredRunning.toInt(), p.autoStart.toInt(), p.exposure.name, p.gatewayPort,
                p.createdAt, p.updatedAt, p.deletedAt,
            ),
        )
    }

    fun updateProject(p: Project) {
        db.execSQL(
            """UPDATE projects SET name=?,runtime=?,source_kind=?,source_ref=?,active_deployment_id=?,
               desired_running=?,auto_start=?,exposure=?,gateway_port=?,updated_at=?,deleted_at=? WHERE id=?""",
            arrayOf<Any?>(
                p.name, p.runtime, p.sourceKind.name, p.sourceRef, p.activeDeploymentId,
                p.desiredRunning.toInt(), p.autoStart.toInt(), p.exposure.name, p.gatewayPort,
                p.updatedAt, p.deletedAt, p.id,
            ),
        )
    }

    fun project(id: String): Project? =
        q("SELECT * FROM projects WHERE id=?", arrayOf<Any?>(id)).use { c ->
            if (c.moveToFirst()) c.toProject() else null
        }

    fun projectByName(name: String): Project? =
        q("SELECT * FROM projects WHERE name=? AND deleted_at IS NULL", arrayOf<Any?>(name)).use { c ->
            if (c.moveToFirst()) c.toProject() else null
        }

    fun projects(includeDeleted: Boolean = false): List<Project> {
        val sql = if (includeDeleted) {
            "SELECT * FROM projects ORDER BY created_at DESC"
        } else {
            "SELECT * FROM projects WHERE deleted_at IS NULL ORDER BY created_at DESC"
        }
        return q(sql, emptyArray<Any?>()).use { c -> c.mapAll { it.toProject() } }
    }

    fun trashedProjects(): List<Project> =
        q("SELECT * FROM projects WHERE deleted_at IS NOT NULL ORDER BY deleted_at DESC", emptyArray<Any?>())
            .use { c -> c.mapAll { it.toProject() } }

    fun purgeProject(id: String) {
        tx { d ->
            for (table in listOf("logs", "events", "jobs", "telegram_processed")) {
                d.execSQL("DELETE FROM $table WHERE project_id=?", arrayOf<Any?>(id))
            }
            d.execSQL("DELETE FROM projects WHERE id=?", arrayOf<Any?>(id))
        }
    }

    private fun Cursor.toProject() = Project(
        id = str("id"),
        name = str("name"),
        runtime = str("runtime"),
        sourceKind = SourceKind.valueOf(str("source_kind")),
        sourceRef = strOrNull("source_ref"),
        activeDeploymentId = strOrNull("active_deployment_id"),
        desiredRunning = int("desired_running") != 0,
        autoStart = int("auto_start") != 0,
        exposure = Exposure.valueOf(str("exposure")),
        gatewayPort = intOrNull("gateway_port"),
        createdAt = long("created_at"),
        updatedAt = long("updated_at"),
        deletedAt = longOrNull("deleted_at"),
    )

    // endregion

    // region deployments

    fun nextDeploymentVersion(projectId: String): Int =
        q("SELECT COALESCE(MAX(version),0)+1 FROM deployments WHERE project_id=?", arrayOf<Any?>(projectId))
            .use { c -> if (c.moveToFirst()) c.getInt(0) else 1 }

    fun insertDeployment(d: Deployment) {
        db.execSQL(
            """INSERT INTO deployments(id,project_id,version,status,manifest_yaml,source_checksum,deps_key,message,created_at,finished_at)
               VALUES(?,?,?,?,?,?,?,?,?,?)""",
            arrayOf<Any?>(d.id, d.projectId, d.version, d.status.name, d.manifestYaml, d.sourceChecksum, d.depsKey, d.message, d.createdAt, d.finishedAt),
        )
    }

    fun updateDeployment(d: Deployment) {
        db.execSQL(
            "UPDATE deployments SET status=?,source_checksum=?,deps_key=?,message=?,finished_at=? WHERE id=?",
            arrayOf<Any?>(d.status.name, d.sourceChecksum, d.depsKey, d.message, d.finishedAt, d.id),
        )
    }

    fun deployment(id: String): Deployment? =
        q("SELECT * FROM deployments WHERE id=?", arrayOf<Any?>(id)).use { c ->
            if (c.moveToFirst()) c.toDeployment() else null
        }

    fun deployments(projectId: String): List<Deployment> =
        q("SELECT * FROM deployments WHERE project_id=? ORDER BY version DESC", arrayOf<Any?>(projectId))
            .use { c -> c.mapAll { it.toDeployment() } }

    fun recentDeployments(limit: Int = 100): List<Deployment> =
        q("SELECT * FROM deployments ORDER BY created_at DESC LIMIT ?", arrayOf<Any?>(limit))
            .use { c -> c.mapAll { it.toDeployment() } }

    fun deploymentsWithStatus(status: DeploymentStatus): List<Deployment> =
        q("SELECT * FROM deployments WHERE status=?", arrayOf<Any?>(status.name))
            .use { c -> c.mapAll { it.toDeployment() } }

    fun deleteDeployment(id: String) {
        db.execSQL("DELETE FROM deployments WHERE id=?", arrayOf<Any?>(id))
    }

    private fun Cursor.toDeployment() = Deployment(
        id = str("id"),
        projectId = str("project_id"),
        version = int("version"),
        status = DeploymentStatus.valueOf(str("status")),
        manifestYaml = str("manifest_yaml"),
        sourceChecksum = strOrNull("source_checksum"),
        depsKey = strOrNull("deps_key"),
        message = strOrNull("message"),
        createdAt = long("created_at"),
        finishedAt = longOrNull("finished_at"),
    )

    // endregion

    // region env + secrets

    fun setEnv(projectId: String, name: String, value: String) {
        db.execSQL(
            "INSERT INTO env_vars(project_id,name,value) VALUES(?,?,?) ON CONFLICT(project_id,name) DO UPDATE SET value=excluded.value",
            arrayOf<Any?>(projectId, name, value),
        )
    }

    fun deleteEnv(projectId: String, name: String) {
        db.execSQL("DELETE FROM env_vars WHERE project_id=? AND name=?", arrayOf<Any?>(projectId, name))
    }

    fun env(projectId: String): List<EnvVar> =
        q("SELECT name,value FROM env_vars WHERE project_id=? ORDER BY name", arrayOf<Any?>(projectId))
            .use { c -> c.mapAll { EnvVar(it.getString(0), it.getString(1)) } }

    fun putSecret(projectId: String, name: String, ciphertext: ByteArray, at: Long) {
        db.execSQL(
            "INSERT INTO secrets(project_id,name,ciphertext,updated_at) VALUES(?,?,?,?) " +
                "ON CONFLICT(project_id,name) DO UPDATE SET ciphertext=excluded.ciphertext, updated_at=excluded.updated_at",
            arrayOf<Any?>(projectId, name, ciphertext, at),
        )
    }

    fun deleteSecret(projectId: String, name: String) {
        db.execSQL("DELETE FROM secrets WHERE project_id=? AND name=?", arrayOf<Any?>(projectId, name))
    }

    fun secretNames(projectId: String): List<Pair<String, Long>> =
        q("SELECT name,updated_at FROM secrets WHERE project_id=? ORDER BY name", arrayOf<Any?>(projectId))
            .use { c -> c.mapAll { it.getString(0) to it.getLong(1) } }

    fun secretCiphertexts(projectId: String): Map<String, ByteArray> =
        q("SELECT name,ciphertext FROM secrets WHERE project_id=?", arrayOf<Any?>(projectId))
            .use { c -> c.mapAll { it.getString(0) to it.getBlob(1) }.toMap() }

    fun secretCiphertext(projectId: String, name: String): ByteArray? =
        q("SELECT ciphertext FROM secrets WHERE project_id=? AND name=?", arrayOf<Any?>(projectId, name))
            .use { c -> if (c.moveToFirst()) c.getBlob(0) else null }

    // endregion

    // region workloads

    fun upsertWorkload(w: WorkloadRow) {
        db.execSQL(
            """INSERT INTO workloads(project_id,state,pid,deployment_id,restart_count,last_exit_code,last_error,started_at,updated_at,epoch)
               VALUES(?,?,?,?,?,?,?,?,?,?)
               ON CONFLICT(project_id) DO UPDATE SET state=excluded.state,pid=excluded.pid,deployment_id=excluded.deployment_id,
               restart_count=excluded.restart_count,last_exit_code=excluded.last_exit_code,last_error=excluded.last_error,
               started_at=excluded.started_at,updated_at=excluded.updated_at,epoch=excluded.epoch""",
            arrayOf<Any?>(w.projectId, w.state.name, w.pid, w.deploymentId, w.restartCount, w.lastExitCode, w.lastError, w.startedAt, w.updatedAt, w.epoch),
        )
    }

    fun workload(projectId: String): WorkloadRow? =
        q("SELECT * FROM workloads WHERE project_id=?", arrayOf<Any?>(projectId)).use { c ->
            if (c.moveToFirst()) c.toWorkload() else null
        }

    fun workloads(): List<WorkloadRow> =
        q("SELECT * FROM workloads", emptyArray<Any?>()).use { c -> c.mapAll { it.toWorkload() } }

    private fun Cursor.toWorkload() = WorkloadRow(
        projectId = str("project_id"),
        state = WorkloadState.valueOf(str("state")),
        pid = longOrNull("pid"),
        deploymentId = strOrNull("deployment_id"),
        restartCount = int("restart_count"),
        lastExitCode = intOrNull("last_exit_code"),
        lastError = strOrNull("last_error"),
        startedAt = longOrNull("started_at"),
        updatedAt = long("updated_at"),
        epoch = strOrNull("epoch"),
    )

    // endregion

    // region jobs

    /** Inserts a job unless one with the same idempotency key exists. Returns true if inserted. */
    fun insertJobIfAbsent(j: JobRecord, payload: String?): Boolean {
        val stmt = db.compileStatement(
            """INSERT OR IGNORE INTO jobs(id,project_id,type,payload,idempotency_key,idempotent,status,attempt,max_attempts,
               created_at,available_at,lease_expires_at,started_at,completed_at,last_error,last_error_category)
               VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
        )
        stmt.use { s ->
            val args = arrayOf<Any?>(
                j.id, j.projectId, j.type, payload, j.idempotencyKey, j.idempotent.toInt(), j.status.name,
                j.attempt, j.maxAttempts, j.createdAt, j.availableAt, j.leaseExpiresAt, j.startedAt,
                j.completedAt, j.lastError, j.lastErrorCategory?.name,
            )
            args.forEachIndexed { i, v -> bind(s, i + 1, v) }
            return s.executeUpdateDelete() > 0
        }
    }

    fun updateJob(j: JobRecord) {
        db.execSQL(
            """UPDATE jobs SET status=?,attempt=?,available_at=?,lease_expires_at=?,started_at=?,completed_at=?,
               last_error=?,last_error_category=? WHERE id=?""",
            arrayOf<Any?>(
                j.status.name, j.attempt, j.availableAt, j.leaseExpiresAt, j.startedAt, j.completedAt,
                j.lastError, j.lastErrorCategory?.name, j.id,
            ),
        )
    }

    /**
     * Atomically leases a job if it is still in the status we read it in. Returns false if another
     * worker got there first, which makes concurrent workers safe without row locks.
     */
    fun compareAndLeaseJob(leased: JobRecord, expectedStatus: JobStatus): Boolean {
        val stmt = db.compileStatement(
            "UPDATE jobs SET status=?,attempt=?,lease_expires_at=?,started_at=? WHERE id=? AND status=?",
        )
        stmt.use { s ->
            bind(s, 1, leased.status.name)
            bind(s, 2, leased.attempt)
            bind(s, 3, leased.leaseExpiresAt)
            bind(s, 4, leased.startedAt)
            bind(s, 5, leased.id)
            bind(s, 6, expectedStatus.name)
            return s.executeUpdateDelete() == 1
        }
    }

    fun job(id: String): Pair<JobRecord, String?>? =
        q("SELECT * FROM jobs WHERE id=?", arrayOf<Any?>(id)).use { c ->
            if (c.moveToFirst()) c.toJob() to c.strOrNull("payload") else null
        }

    fun dueJobs(now: Long, limit: Int): List<Pair<JobRecord, String?>> =
        q(
            "SELECT * FROM jobs WHERE status IN ('PENDING','RETRY_WAIT') AND available_at<=? ORDER BY available_at LIMIT ?",
            arrayOf<Any?>(now, limit),
        ).use { c -> c.mapAll { it.toJob() to it.strOrNull("payload") } }

    fun runningJobs(): List<JobRecord> =
        q("SELECT * FROM jobs WHERE status='RUNNING'", emptyArray<Any?>()).use { c -> c.mapAll { it.toJob() } }

    fun nextJobAvailableAt(): Long? =
        q("SELECT MIN(available_at) FROM jobs WHERE status IN ('PENDING','RETRY_WAIT')", emptyArray<Any?>())
            .use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }

    fun jobs(limit: Int = 200, status: JobStatus? = null): List<JobRecord> {
        val (sql, args) = if (status == null) {
            "SELECT * FROM jobs ORDER BY created_at DESC LIMIT ?" to arrayOf<Any?>(limit)
        } else {
            "SELECT * FROM jobs WHERE status=? ORDER BY created_at DESC LIMIT ?" to arrayOf<Any?>(status.name, limit)
        }
        return q(sql, args).use { c -> c.mapAll { it.toJob() } }
    }

    fun countJobs(status: JobStatus): Int =
        q("SELECT COUNT(*) FROM jobs WHERE status=?", arrayOf<Any?>(status.name))
            .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    fun pruneFinishedJobs(olderThan: Long) {
        db.execSQL(
            "DELETE FROM jobs WHERE status IN ('SUCCEEDED','CANCELLED') AND completed_at IS NOT NULL AND completed_at<?",
            arrayOf<Any?>(olderThan),
        )
    }

    private fun Cursor.toJob() = JobRecord(
        id = str("id"),
        projectId = str("project_id"),
        type = str("type"),
        payloadRef = null,
        idempotencyKey = strOrNull("idempotency_key"),
        idempotent = int("idempotent") != 0,
        status = JobStatus.valueOf(str("status")),
        attempt = int("attempt"),
        maxAttempts = int("max_attempts"),
        createdAt = long("created_at"),
        availableAt = long("available_at"),
        leaseExpiresAt = longOrNull("lease_expires_at"),
        startedAt = longOrNull("started_at"),
        completedAt = longOrNull("completed_at"),
        lastError = strOrNull("last_error"),
        lastErrorCategory = strOrNull("last_error_category")?.let { FailureCategory.valueOf(it) },
    )

    // endregion

    // region events + logs

    fun addEvent(projectId: String?, at: Long, level: LogLevel, kind: String, message: String): Long {
        val stmt = db.compileStatement("INSERT INTO events(project_id,at,level,kind,message) VALUES(?,?,?,?,?)")
        stmt.use { s ->
            bind(s, 1, projectId); bind(s, 2, at); bind(s, 3, level.name); bind(s, 4, kind); bind(s, 5, message)
            return s.executeInsert()
        }
    }

    fun events(limit: Int = 200, projectId: String? = null): List<EventRecord> {
        val (sql, args) = if (projectId == null) {
            "SELECT * FROM events ORDER BY id DESC LIMIT ?" to arrayOf<Any?>(limit)
        } else {
            "SELECT * FROM events WHERE project_id=? ORDER BY id DESC LIMIT ?" to arrayOf<Any?>(projectId, limit)
        }
        return q(sql, args).use { c ->
            c.mapAll {
                EventRecord(
                    id = it.long("id"),
                    projectId = it.strOrNull("project_id"),
                    at = it.long("at"),
                    level = LogLevel.valueOf(it.str("level")),
                    kind = it.str("kind"),
                    message = it.str("message"),
                )
            }
        }
    }

    fun pruneEvents(keep: Int) {
        db.execSQL(
            "DELETE FROM events WHERE id <= (SELECT id FROM events ORDER BY id DESC LIMIT 1 OFFSET ?)",
            arrayOf<Any?>(keep),
        )
    }

    fun insertLogs(projectId: String, deploymentId: String?, entries: List<LogEntry>) {
        if (entries.isEmpty()) return
        tx { d ->
            val stmt = d.compileStatement(
                "INSERT INTO logs(project_id,deployment_id,at,level,source,message) VALUES(?,?,?,?,?,?)",
            )
            stmt.use { s ->
                for (e in entries) {
                    s.clearBindings()
                    bind(s, 1, projectId); bind(s, 2, deploymentId); bind(s, 3, e.epochMillis)
                    bind(s, 4, e.level.name); bind(s, 5, e.source.name); bind(s, 6, e.message)
                    s.executeInsert()
                }
            }
        }
    }

    fun logs(projectId: String, limit: Int = 1_000): List<StoredLog> =
        q(
            "SELECT * FROM (SELECT * FROM logs WHERE project_id=? ORDER BY id DESC LIMIT ?) ORDER BY id ASC",
            arrayOf<Any?>(projectId, limit),
        ).use { c ->
            c.mapAll {
                StoredLog(
                    id = it.long("id"),
                    projectId = it.str("project_id"),
                    deploymentId = it.strOrNull("deployment_id"),
                    at = it.long("at"),
                    level = LogLevel.valueOf(it.str("level")),
                    source = LogSource.valueOf(it.str("source")),
                    message = it.str("message"),
                )
            }
        }

    /** Keeps at most [keep] newest log rows per project. Returns rows deleted. */
    fun pruneLogs(projectId: String, keep: Int) {
        db.execSQL(
            """DELETE FROM logs WHERE project_id=? AND id <= (
                 SELECT id FROM logs WHERE project_id=? ORDER BY id DESC LIMIT 1 OFFSET ?)""",
            arrayOf<Any?>(projectId, projectId, keep),
        )
    }

    fun clearLogs(projectId: String) {
        db.execSQL("DELETE FROM logs WHERE project_id=?", arrayOf<Any?>(projectId))
    }

    // endregion

    // region settings

    fun setting(key: String): String? =
        q("SELECT value FROM settings WHERE key=?", arrayOf<Any?>(key))
            .use { c -> if (c.moveToFirst()) c.getString(0) else null }

    fun putSetting(key: String, value: String) {
        db.execSQL(
            "INSERT INTO settings(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            arrayOf<Any?>(key, value),
        )
    }

    // endregion

    // region telegram

    fun telegramBots(projectId: String): List<TelegramBot> =
        q("SELECT * FROM telegram_bots WHERE project_id=? ORDER BY bot_id", arrayOf<Any?>(projectId)).use { c -> c.mapAll { it.toTelegramBot() } }

    fun telegramBot(projectId: String, botId: String): TelegramBot? =
        q("SELECT * FROM telegram_bots WHERE project_id=? AND bot_id=?", arrayOf<Any?>(projectId, botId)).use { c ->
            if (c.moveToFirst()) c.toTelegramBot() else null
        }

    fun allTelegramBots(): List<TelegramBot> =
        q("SELECT * FROM telegram_bots", emptyArray<Any?>()).use { c -> c.mapAll { it.toTelegramBot() } }

    fun upsertTelegramBot(t: TelegramBot) {
        db.execSQL(
            """INSERT INTO telegram_bots(project_id,bot_id,username,enabled,delivery_path,update_offset,status,status_detail,updated_at) VALUES(?,?,?,?,?,?,?,?,?)
               ON CONFLICT(project_id,bot_id) DO UPDATE SET username=excluded.username,enabled=excluded.enabled,delivery_path=excluded.delivery_path,
               update_offset=excluded.update_offset,status=excluded.status,status_detail=excluded.status_detail,updated_at=excluded.updated_at""",
            arrayOf<Any?>(t.projectId, t.botId, t.username, t.enabled.toInt(), t.deliveryPath, t.offset, t.status, t.statusDetail, t.updatedAt),
        )
    }

    fun deleteTelegramBot(projectId: String, botId: String) {
        tx { d ->
            d.execSQL("DELETE FROM telegram_processed WHERE project_id=? AND bot_id=?", arrayOf<Any?>(projectId, botId))
            d.execSQL("DELETE FROM telegram_bots WHERE project_id=? AND bot_id=?", arrayOf<Any?>(projectId, botId))
        }
    }

    /**
     * Records an update as processed for one bot and advances that bot's offset in one transaction.
     * Returns false if the update had already been recorded (a duplicate delivery after a lost ack).
     */
    fun markTelegramUpdate(projectId: String, botId: String, updateId: Long, newOffset: Long, at: Long): Boolean = tx { d ->
        val stmt = d.compileStatement("INSERT OR IGNORE INTO telegram_processed(project_id,bot_id,update_id,at) VALUES(?,?,?,?)")
        val inserted = stmt.use { s ->
            bind(s, 1, projectId); bind(s, 2, botId); bind(s, 3, updateId); bind(s, 4, at)
            s.executeUpdateDelete() > 0
        }
        d.execSQL(
            "UPDATE telegram_bots SET update_offset=MAX(update_offset, ?), updated_at=? WHERE project_id=? AND bot_id=?",
            arrayOf<Any?>(newOffset, at, projectId, botId),
        )
        inserted
    }

    fun pruneTelegramProcessed(olderThan: Long) {
        db.execSQL("DELETE FROM telegram_processed WHERE at<?", arrayOf<Any?>(olderThan))
    }

    private fun Cursor.toTelegramBot() = TelegramBot(
        projectId = str("project_id"),
        botId = str("bot_id"),
        username = strOrNull("username"),
        enabled = int("enabled") != 0,
        deliveryPath = str("delivery_path"),
        offset = long("update_offset"),
        status = str("status"),
        statusDetail = strOrNull("status_detail"),
        updatedAt = long("updated_at"),
    )

    // endregion

    /** Runs SQLCipher's integrity check. Returns null when healthy, else the problems reported. */
    fun integrityCheck(): String? =
        q("PRAGMA integrity_check", emptyArray<Any?>()).use { c ->
            val rows = c.mapAll { it.getString(0) }
            if (rows.size == 1 && rows[0] == "ok") null else rows.joinToString("; ")
        }

    fun cipherVersion(): String? =
        q("PRAGMA cipher_version", emptyArray<Any?>()).use { c -> if (c.moveToFirst()) c.getString(0) else null }

    private fun bind(s: net.zetetic.database.sqlcipher.SQLiteStatement, index: Int, v: Any?) {
        when (v) {
            null -> s.bindNull(index)
            is String -> s.bindString(index, v)
            is Int -> s.bindLong(index, v.toLong())
            is Long -> s.bindLong(index, v)
            is Boolean -> s.bindLong(index, if (v) 1 else 0)
            is ByteArray -> s.bindBlob(index, v)
            is Double -> s.bindDouble(index, v)
            else -> s.bindString(index, v.toString())
        }
    }
}

private fun Boolean.toInt() = if (this) 1 else 0

private fun Cursor.str(col: String): String = getString(getColumnIndexOrThrow(col))
private fun Cursor.strOrNull(col: String): String? = getColumnIndexOrThrow(col).let { if (isNull(it)) null else getString(it) }
private fun Cursor.int(col: String): Int = getInt(getColumnIndexOrThrow(col))
private fun Cursor.intOrNull(col: String): Int? = getColumnIndexOrThrow(col).let { if (isNull(it)) null else getInt(it) }
private fun Cursor.long(col: String): Long = getLong(getColumnIndexOrThrow(col))
private fun Cursor.longOrNull(col: String): Long? = getColumnIndexOrThrow(col).let { if (isNull(it)) null else getLong(it) }

private inline fun <T> Cursor.mapAll(f: (Cursor) -> T): List<T> {
    val out = ArrayList<T>(count.coerceAtLeast(0))
    while (moveToNext()) out += f(this)
    return out
}
