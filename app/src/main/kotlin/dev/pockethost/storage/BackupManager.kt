package dev.pockethost.storage

import dev.pockethost.core.backup.BackupFormat
import dev.pockethost.data.Exposure
import dev.pockethost.data.SourceKind
import dev.pockethost.data.Store
import dev.pockethost.observability.EventLog
import dev.pockethost.project.FileOps
import dev.pockethost.project.ProjectManager
import dev.pockethost.project.ProjectPaths
import dev.pockethost.security.SecretStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Portable, encrypted backups of projects (source, data volumes, configuration) and, only when the
 * user explicitly opts in, their secrets.
 *
 * Restores never overwrite an existing project. Each backed-up project is restored as a new
 * project (renamed if the name is taken), and every file is checked against the SHA-256 recorded
 * at backup time.
 */
class BackupManager(
    private val store: Store,
    private val paths: ProjectPaths,
    private val projects: ProjectManager,
    private val secrets: SecretStore,
    private val events: EventLog,
) {
    @Serializable
    data class Manifest(
        val format: Int = 1,
        val createdAt: Long,
        val includesSecrets: Boolean,
        val projects: List<ProjectEntry>,
        /** path inside the archive -> sha256 */
        val files: Map<String, String>,
    )

    @Serializable
    data class ProjectEntry(
        val id: String,
        val name: String,
        val runtime: String,
        val autoStart: Boolean,
        val env: Map<String, String>,
        val secrets: Map<String, String> = emptyMap(),
    )

    data class RestoreResult(val restored: List<String>, val renamed: Map<String, String>, val includedSecrets: Boolean)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** Writes an encrypted backup of [projectIds] to [out]. */
    fun create(out: OutputStream, projectIds: List<String>, passphrase: CharArray, includeSecrets: Boolean, iterations: Int = dev.pockethost.core.crypto.Pbkdf2.DEFAULT_ITERATIONS) {
        val list = projectIds.mapNotNull { store.project(it) }
        val sums = LinkedHashMap<String, String>()
        val entries = list.map { p ->
            ProjectEntry(
                id = p.id,
                name = p.name,
                runtime = p.runtime,
                autoStart = p.autoStart,
                env = store.env(p.id).associate { it.name to it.value },
                secrets = if (includeSecrets) secrets.reveal(p.id).filterKeys { !secrets.isReserved(it) } else emptyMap(),
            )
        }
        BackupFormat.write(out, passphrase, iterations) { zip ->
            for (p in list) {
                addTree(zip, paths.source(p.id), "projects/${p.id}/source", sums)
                addTree(zip, paths.volumes(p.id), "projects/${p.id}/volumes", sums)
            }
            // The manifest goes last so it can carry every file's checksum.
            val manifest = Manifest(createdAt = System.currentTimeMillis(), includesSecrets = includeSecrets, projects = entries, files = sums)
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(json.encodeToString(Manifest.serializer(), manifest).toByteArray())
            zip.closeEntry()
        }
        events.info(null, "backup_created", "Encrypted backup of ${list.size} project(s)" + if (includeSecrets) " including secrets" else " (secrets excluded)")
    }

    /** Restores every project in the backup as a new project. */
    fun restore(input: InputStream, passphrase: CharArray, workDir: File): RestoreResult {
        val staging = File(workDir, "restore-${System.nanoTime()}")
        FileOps.deleteTree(staging)
        staging.mkdirs()
        try {
            val actualSums = HashMap<String, String>()
            val manifestBytes = BackupFormat.read(input, passphrase) { zip -> extract(zip, staging, actualSums) }
                ?: throw IllegalStateException("Backup has no manifest; it may be damaged")
            val manifest = json.decodeFromString(Manifest.serializer(), manifestBytes.decodeToString())
            // Integrity: every listed file must be present and unchanged.
            for ((path, sum) in manifest.files) {
                val actual = actualSums[path] ?: throw IllegalStateException("Backup is missing $path")
                if (actual != sum) throw IllegalStateException("Backup file $path failed its checksum")
            }

            val restored = mutableListOf<String>()
            val renamed = LinkedHashMap<String, String>()
            for (entry in manifest.projects) {
                val name = uniqueName(entry.name)
                if (name != entry.name) renamed[entry.name] = name
                val src = File(staging, "projects/${entry.id}/source")
                val result = projects.createWith(name, SourceKind.ZIP, "backup") { dir ->
                    if (src.isDirectory) FileOps.copyTree(src, dir)
                }
                val created = (result as? ProjectManager.CreateResult.Created)?.project
                    ?: throw IllegalStateException("Could not restore ${entry.name}: ${(result as ProjectManager.CreateResult.Rejected).reason}")
                val vols = File(staging, "projects/${entry.id}/volumes")
                if (vols.isDirectory) FileOps.copyTree(vols, paths.volumes(created.id))
                entry.env.forEach { (k, v) -> store.setEnv(created.id, k, v) }
                entry.secrets.forEach { (k, v) -> secrets.put(created.id, k, v) }
                store.updateProject(created.copy(autoStart = entry.autoStart, exposure = Exposure.LOCAL))
                restored += name
            }
            events.info(null, "backup_restored", "Restored ${restored.size} project(s) from a backup. Deploy them to run.")
            return RestoreResult(restored, renamed, manifest.includesSecrets)
        } finally {
            FileOps.deleteTree(staging)
        }
    }

    private fun uniqueName(base: String): String {
        if (store.projectByName(base) == null) return base
        var i = 2
        while (true) {
            val n = "$base-restored${if (i == 2) "" else "-$i"}".take(40).trimEnd('-')
            if (store.projectByName(n) == null) return n
            i++
        }
    }

    /** Adds regular files under [dir] (symlinks are never followed) with their checksums. */
    private fun addTree(zip: ZipOutputStream, dir: File, prefix: String, sums: MutableMap<String, String>) {
        val base = dir.toPath()
        if (!Files.isDirectory(base)) return
        Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                val rel = base.relativize(file).toString().replace(File.separatorChar, '/')
                val name = "$prefix/$rel"
                val md = MessageDigest.getInstance("SHA-256")
                zip.putNextEntry(ZipEntry(name))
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
                sums[name] = md.digest().toHex()
                return FileVisitResult.CONTINUE
            }
        })
    }

    /** Extracts into [dest] with path checks; returns the manifest bytes. */
    private fun extract(zip: ZipInputStream, dest: File, sums: MutableMap<String, String>): ByteArray? {
        var manifest: ByteArray? = null
        while (true) {
            val e = zip.nextEntry ?: break
            val name = e.name
            if (name.startsWith("/") || name.split('/').any { it == ".." }) throw IllegalStateException("Unsafe path in backup: $name")
            if (name == MANIFEST) {
                manifest = zip.readBytes()
                continue
            }
            if (e.isDirectory) continue
            val out = File(dest, name)
            if (!FileOps.isInside(dest, out)) throw IllegalStateException("Unsafe path in backup: $name")
            out.parentFile?.mkdirs()
            val md = MessageDigest.getInstance("SHA-256")
            out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = zip.read(buf)
                    if (n == -1) break
                    md.update(buf, 0, n)
                    o.write(buf, 0, n)
                }
            }
            sums[name] = md.digest().toHex()
        }
        return manifest
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    companion object {
        const val MANIFEST = "backup.json"
    }
}
