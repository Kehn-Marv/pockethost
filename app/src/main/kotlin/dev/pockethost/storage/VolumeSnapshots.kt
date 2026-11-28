package dev.pockethost.storage

import dev.pockethost.core.dataimport.DirectorySwap
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.observability.EventLog
import dev.pockethost.project.FileOps
import dev.pockethost.project.ProjectPaths
import dev.pockethost.supervisor.Supervisor
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Point-in-time snapshots of a project's data volumes, kept on the device.
 *
 * A snapshot covers all of the project's volumes, or one volume when [create] is given a volume
 * name (data imports use that, so undoing an import touches only the volume it changed). If the
 * project is running it is paused (SIGSTOP) for the copy so files such as SQLite databases are
 * captured in a consistent state, then resumed. Restoring first takes a safety snapshot of the
 * current data, so a restore can itself be undone, and switches the data in through
 * [DirectorySwap], so a crash during a restore never leaves an empty volume behind.
 */
class VolumeSnapshots(
    private val paths: ProjectPaths,
    private val supervisor: Supervisor,
    private val events: EventLog,
) {
    data class Snapshot(
        val id: String,
        val file: File,
        val createdAt: Long,
        val bytes: Long,
        val note: String?,
        /** The one volume this snapshot covers, or null for all volumes. */
        val volume: String?,
        /** Taken by PocketHost itself (before an import, deploy or restore); pruned automatically. */
        val automatic: Boolean,
    )

    fun dir(projectId: String) = File(paths.root(projectId), "snapshots")

    fun list(projectId: String): List<Snapshot> =
        dir(projectId).listFiles { f -> f.name.endsWith(".zip") }?.map { f ->
            val id = f.name.removeSuffix(".zip")
            val note = File(dir(projectId), "$id.note").takeIf { it.exists() }?.readText()
            val scope = readScope(f)
            Snapshot(id, f, id.substringBefore('-').toLongOrNull() ?: f.lastModified(), f.length(), note, scope["volume"], scope["auto"] == "true")
        }?.sortedByDescending { it.createdAt } ?: emptyList()

    fun get(projectId: String, snapshotId: String): Snapshot? = list(projectId).firstOrNull { it.id == snapshotId }

    /**
     * Takes a snapshot of all volumes, or only of [volume]. [automatic] marks snapshots PocketHost
     * takes on its own; only the newest [KEEP_AUTOMATIC] of those are kept.
     */
    fun create(projectId: String, note: String? = null, volume: String? = null, automatic: Boolean = false, prune: Boolean = true): Snapshot {
        val paused = supervisor.snapshot(projectId)?.state == WorkloadState.RUNNING && supervisor.pause(projectId)
        try {
            val now = System.currentTimeMillis()
            val id = "$now-${(1000..9999).random()}"
            val d = dir(projectId).apply { mkdirs() }
            val tmp = File(d, "$id.zip.tmp")
            val sums = StringBuilder()
            ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
                // The scope entry comes first so a restore knows what it is restoring before any data.
                zip.putNextEntry(ZipEntry(SCOPE))
                zip.write(("volume=${volume ?: ""}\nauto=$automatic\n").toByteArray())
                zip.closeEntry()
                val base = paths.volumes(projectId).toPath()
                val walkRoot = if (volume != null) paths.volume(projectId, volume).toPath() else base
                if (Files.isDirectory(walkRoot, LinkOption.NOFOLLOW_LINKS)) {
                    Files.walkFileTree(walkRoot, object : SimpleFileVisitor<Path>() {
                        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                            if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                            val rel = base.relativize(file).toString().replace(File.separatorChar, '/')
                            val md = MessageDigest.getInstance("SHA-256")
                            zip.putNextEntry(ZipEntry(rel))
                            file.toFile().inputStream().use { input ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n == -1) break
                                    md.update(buf, 0, n)
                                    zip.write(buf, 0, n)
                                }
                            }
                            zip.closeEntry()
                            sums.append(md.digest().joinToString("") { "%02x".format(it) }).append("  ").append(rel).append('\n')
                            return FileVisitResult.CONTINUE
                        }
                    })
                }
                zip.putNextEntry(ZipEntry(SUMS))
                zip.write(sums.toString().toByteArray())
                zip.closeEntry()
            }
            val file = File(d, "$id.zip")
            if (!tmp.renameTo(file)) throw IllegalStateException("could not finalise the snapshot")
            note?.let { File(d, "$id.note").writeText(it) }
            val what = volume?.let { "volume '$it'" } ?: "all volumes"
            events.info(projectId, "snapshot_created", "Data snapshot of $what taken (${file.length() / 1024} KB)" + if (paused) "; workload paused during the copy" else "")
            if (automatic && prune) pruneAutomatic(projectId, except = id)
            return Snapshot(id, file, now, file.length(), note, volume, automatic)
        } finally {
            if (paused) supervisor.resume(projectId)
        }
    }

    /** Verifies a snapshot's contents against its recorded checksums. Returns problems found. */
    fun verify(projectId: String, snapshotId: String): List<String> {
        val file = File(dir(projectId), "$snapshotId.zip")
        if (!file.isFile) return listOf("Snapshot $snapshotId no longer exists")
        val expected = HashMap<String, String>()
        val actual = HashMap<String, String>()
        ZipInputStream(file.inputStream().buffered()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                when (e.name) {
                    SCOPE -> Unit
                    SUMS -> zip.readBytes().decodeToString().lines().filter { it.isNotBlank() }.forEach {
                        expected[it.substringAfter("  ")] = it.substringBefore("  ")
                    }
                    else -> {
                        val md = MessageDigest.getInstance("SHA-256")
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = zip.read(buf)
                            if (n == -1) break
                            md.update(buf, 0, n)
                        }
                        actual[e.name] = md.digest().joinToString("") { "%02x".format(it) }
                    }
                }
            }
        }
        val problems = mutableListOf<String>()
        expected.forEach { (path, sum) -> if (actual[path] != sum) problems += "$path does not match its checksum" }
        return problems
    }

    /**
     * Replaces the data a snapshot covers (one volume, or all volumes) with the snapshot. The
     * workload must be stopped. A safety snapshot of the current data is taken first.
     */
    fun restore(projectId: String, snapshotId: String) {
        val state = supervisor.snapshot(projectId)?.state
        require(state == null || !state.isActive) { "Stop the project before restoring its data" }
        val snapshotFile = File(dir(projectId), "$snapshotId.zip")
        require(snapshotFile.isFile) { "That snapshot no longer exists" }
        val problems = verify(projectId, snapshotId)
        require(problems.isEmpty()) { "Snapshot is damaged: ${problems.first()}" }
        val volume = readScope(snapshotFile)["volume"]
        // No pruning yet: it could delete the very snapshot being restored.
        val safety = create(projectId, note = "Automatic safety snapshot before restoring $snapshotId", volume = volume, automatic = true, prune = false)

        val swap = DirectorySwap(paths.root(projectId).toPath())
        val staging = swap.newStagingDir("restore")
        try {
            val prefix = volume?.let { "$it/" }
            ZipInputStream(snapshotFile.inputStream().buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    if (e.name == SUMS || e.name == SCOPE || e.isDirectory) continue
                    if (e.name.startsWith("/") || e.name.split('/').any { it == ".." }) throw IllegalStateException("unsafe path ${e.name}")
                    val rel = if (prefix != null) {
                        if (!e.name.startsWith(prefix)) continue
                        e.name.removePrefix(prefix)
                    } else {
                        e.name
                    }
                    if (rel.isEmpty()) continue
                    val out = staging.resolve(rel).toFile()
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zip.copyTo(it) }
                }
            }
            val target = if (volume != null) paths.volume(projectId, volume) else paths.volumes(projectId)
            swap.replace(target.toPath(), staging)
        } catch (e: Exception) {
            FileOps.deleteTree(staging.toFile())
            throw e
        }
        pruneAutomatic(projectId, except = safety.id)
        val what = volume?.let { "volume '$it'" } ?: "all volumes"
        events.warn(projectId, "snapshot_restored", "Data of $what restored from snapshot $snapshotId (a safety snapshot of the previous data was kept)")
    }

    fun delete(projectId: String, snapshotId: String) {
        File(dir(projectId), "$snapshotId.zip").delete()
        File(dir(projectId), "$snapshotId.note").delete()
    }

    /**
     * Keeps only the newest [KEEP_AUTOMATIC] automatic snapshots of a project (plus [except]), so
     * snapshots PocketHost takes on its own cannot fill the phone. Snapshots the user took are kept.
     */
    fun pruneAutomatic(projectId: String, except: String? = null) {
        list(projectId).filter { it.automatic && it.id != except }.drop(KEEP_AUTOMATIC - 1).forEach { delete(projectId, it.id) }
    }

    /** Scope entries: `volume=<name or empty>` and `auto=<true|false>`. Old snapshots have none. */
    private fun readScope(file: File): Map<String, String> = runCatching {
        ZipFile(file).use { z ->
            val entry = z.getEntry(SCOPE) ?: return@use emptyMap()
            z.getInputStream(entry).use { it.readBytes() }.decodeToString().lines()
                .filter { '=' in it }
                .associate { it.substringBefore('=') to it.substringAfter('=') }
                .filterValues { it.isNotEmpty() }
        }
    }.getOrDefault(emptyMap())

    companion object {
        private const val SUMS = ".pockethost-checksums"
        private const val SCOPE = ".pockethost-scope"
        const val KEEP_AUTOMATIC = 3
    }
}
