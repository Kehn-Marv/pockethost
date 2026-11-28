package dev.pockethost.project

import android.content.ContentResolver
import android.net.Uri
import dev.pockethost.core.manifest.Manifest
import dev.pockethost.core.manifest.ManifestParser
import dev.pockethost.core.util.IdGenerator
import dev.pockethost.data.EnvVar
import dev.pockethost.data.Exposure
import dev.pockethost.data.Project
import dev.pockethost.data.SourceKind
import dev.pockethost.data.Store
import dev.pockethost.observability.EventLog
import dev.pockethost.security.SecretStore
import java.io.File

/**
 * Creates, imports, edits, trashes, restores and purges projects.
 *
 * Deletion is two-phase. [trash] only marks a project deleted and stops it; its files and data stay
 * intact for [RECOVERY_WINDOW_MS] and can be restored. [purge] is the only operation that destroys
 * data, and the UI requires the user to type the project name to confirm it.
 */
class ProjectManager(
    private val store: Store,
    private val paths: ProjectPaths,
    private val secrets: SecretStore,
    private val events: EventLog,
    private val ids: IdGenerator = IdGenerator(),
) {
    sealed interface CreateResult {
        data class Created(val project: Project) : CreateResult
        data class Rejected(val reason: String) : CreateResult
    }

    fun list(): List<Project> = store.projects()
    fun trash(): List<Project> = store.trashedProjects()
    fun get(id: String): Project? = store.project(id)

    fun validateName(name: String): String? = when {
        !NAME.matches(name) -> "Use 1-40 lowercase letters, digits or hyphens (not at the start or end)"
        store.projectByName(name) != null -> "A project named '$name' already exists"
        else -> null
    }

    fun createFromTemplate(templateId: String, name: String): CreateResult {
        validateName(name)?.let { return CreateResult.Rejected(it) }
        val template = Templates.byId(templateId) ?: return CreateResult.Rejected("Unknown template '$templateId'")
        val port = if (template.usesPort) nextFreePort() else 0
        return createWith(name, SourceKind.TEMPLATE, templateId) { dir ->
            for ((rel, content) in Templates.render(template, name, port)) {
                val f = File(dir, rel)
                f.parentFile?.mkdirs()
                f.writeText(content)
            }
        }
    }

    fun importZip(resolver: ContentResolver, uri: Uri, name: String): CreateResult {
        validateName(name)?.let { return CreateResult.Rejected(it) }
        return createWith(name, SourceKind.ZIP, uri.lastPathSegment) { dir ->
            val input = resolver.openInputStream(uri) ?: throw ImportRejected("Could not open the selected file")
            input.use { ZipImporter.extract(it, dir) }
            ensureManifest(dir, name)
        }
    }

    fun importFolder(resolver: ContentResolver, treeUri: Uri, name: String): CreateResult {
        validateName(name)?.let { return CreateResult.Rejected(it) }
        return createWith(name, SourceKind.FOLDER, treeUri.lastPathSegment) { dir ->
            DocumentTreeImporter.copy(resolver, treeUri, dir)
            ensureManifest(dir, name)
        }
    }

    /** Creates a project from a downloaded Git snapshot archive. */
    fun importGitArchive(archive: File, name: String, sourceRef: String): CreateResult {
        validateName(name)?.let { return CreateResult.Rejected(it) }
        return createWith(name, SourceKind.GIT, sourceRef) { dir ->
            archive.inputStream().use { ZipImporter.extract(it, dir) }
            ensureManifest(dir, name)
        }
    }

    /**
     * Replaces a Git project's source with a newer snapshot. The current source is kept until the
     * new one has been extracted and validated, then swapped in one rename, so a failed pull never
     * leaves a half-updated tree. Deployments are untouched until the user deploys.
     *
     * Folders the manifest declares as volumes are data, not code. They go into an empty volume
     * when [mayFillEmptyVolumes] (the workload is not running); otherwise they are left out of the
     * source and the returned message explains how to import them.
     */
    fun replaceSourceFromArchive(id: String, archive: File, mayFillEmptyVolumes: Boolean = false): String? {
        val project = store.project(id) ?: throw IllegalArgumentException("Project not found")
        val source = paths.source(id)
        val staging = File(paths.root(id), "source.incoming")
        FileOps.deleteTree(staging)
        staging.mkdirs()
        val routed: VolumeRouting
        try {
            archive.inputStream().use { ZipImporter.extract(it, staging) }
            // Keep the project's own manifest if the repository does not ship one.
            if (!File(staging, MANIFEST).exists()) File(source, MANIFEST).takeIf { it.isFile }?.copyTo(File(staging, MANIFEST))
            ensureManifest(staging, project.name)
            routed = routeVolumeFolders(id, staging, mayFillEmptyVolumes)
        } catch (e: Exception) {
            FileOps.deleteTree(staging)
            throw e
        }
        val previous = File(paths.root(id), "source.previous")
        FileOps.deleteTree(previous)
        if (!source.renameTo(previous) || !staging.renameTo(source)) {
            if (!source.exists() && previous.exists()) previous.renameTo(source)
            throw IllegalStateException("Could not swap in the new source")
        }
        FileOps.deleteTree(previous)
        events.info(id, "source_pulled", "Pulled the latest source from ${project.sourceRef ?: "the repository"}")
        routed.moved.takeIf { it.isNotEmpty() }?.let { events.info(id, "data_routed", "Moved ${it.joinToString()} from the pulled source into empty volumes") }
        return routed.leftOut.takeIf { it.isNotEmpty() }?.let {
            val msg = "The pulled source has data in ${it.joinToString()}. It was not copied into the project's volumes because they already hold data " +
                "or the app is running. Use Import data on the Overview tab to bring it in."
            events.warn(id, "data_not_routed", msg)
            msg
        }
    }

    /** What happened to source folders that the manifest declares as volumes. */
    data class VolumeRouting(val moved: List<String>, val leftOut: List<String>)

    /**
     * Moves folders that [sourceDir]'s manifest declares as volumes out of the source and into the
     * project's (empty) volumes, so data is stored once and survives deploys. A folder whose volume
     * already has data, or when [mayFillEmptyVolumes] is false, is removed from the source and
     * reported instead: a deploy would never have used it.
     */
    fun routeVolumeFolders(id: String, sourceDir: File, mayFillEmptyVolumes: Boolean): VolumeRouting {
        val text = File(sourceDir, MANIFEST).takeIf { it.isFile }?.readText() ?: return VolumeRouting(emptyList(), emptyList())
        val manifest = (ManifestParser.parse(text) as? ManifestParser.Result.Ok)?.manifest ?: return VolumeRouting(emptyList(), emptyList())
        val moved = mutableListOf<String>()
        val leftOut = mutableListOf<String>()
        for (v in manifest.volumes) {
            val rel = dev.pockethost.core.manifest.ManifestValidator.normalizeVolumePath(v.path)
            if (rel.isEmpty()) continue
            val folder = File(sourceDir, rel)
            if (!folder.isDirectory || FileOps.isSymlink(folder) || !FileOps.isInside(sourceDir, folder)) continue
            if (folder.list().isNullOrEmpty()) {
                FileOps.deleteTree(folder)
                continue
            }
            val volume = paths.volume(id, v.name)
            if (mayFillEmptyVolumes && volume.list().isNullOrEmpty()) {
                FileOps.deleteTree(volume)
                volume.parentFile?.mkdirs()
                if (!folder.renameTo(volume)) {
                    FileOps.copyTree(folder, volume)
                    FileOps.deleteTree(folder)
                }
                moved += "$rel/ → volume '${v.name}'"
            } else {
                FileOps.deleteTree(folder)
                leftOut += "$rel/"
            }
        }
        return VolumeRouting(moved, leftOut)
    }

    /** Creates a project whose source is populated by [populate] (used by the Git importer). */
    fun createWith(name: String, kind: SourceKind, ref: String?, populate: (File) -> Unit): CreateResult {
        validateName(name)?.let { return CreateResult.Rejected(it) }
        val id = ids.newId("prj")
        val source = paths.source(id)
        try {
            source.mkdirs()
            populate(source)
        } catch (e: ImportRejected) {
            FileOps.deleteTree(paths.root(id))
            return CreateResult.Rejected(e.message ?: "Import rejected")
        } catch (e: Exception) {
            FileOps.deleteTree(paths.root(id))
            return CreateResult.Rejected("Import failed: ${e.message ?: e::class.simpleName}")
        }
        paths.volumes(id).mkdirs()
        paths.home(id).mkdirs()
        // A new project's volumes are empty, so data folders in the imported source move straight in.
        val routed = runCatching { routeVolumeFolders(id, source, mayFillEmptyVolumes = true) }.getOrNull()
        val now = System.currentTimeMillis()
        val project = Project(
            id = id, name = name, runtime = "python", sourceKind = kind, sourceRef = ref,
            activeDeploymentId = null, desiredRunning = false, autoStart = false,
            exposure = Exposure.LOCAL, gatewayPort = null, createdAt = now, updatedAt = now, deletedAt = null,
        )
        store.insertProject(project)
        events.info(id, "project_created", "Created '$name' from ${kind.name.lowercase()}")
        routed?.moved?.takeIf { it.isNotEmpty() }?.let {
            events.info(id, "data_routed", "Moved ${it.joinToString()} out of the source, so the data is stored once and kept across deploys")
        }
        return CreateResult.Created(project)
    }

    fun update(project: Project): Project {
        val updated = project.copy(updatedAt = System.currentTimeMillis())
        store.updateProject(updated)
        return updated
    }

    /** Soft delete: recoverable until the recovery window passes. */
    fun trash(id: String) {
        val p = store.project(id) ?: return
        store.updateProject(p.copy(deletedAt = System.currentTimeMillis(), desiredRunning = false, autoStart = false, updatedAt = System.currentTimeMillis()))
        events.warn(id, "project_trashed", "Moved '${p.name}' to the trash. It can be restored for ${RECOVERY_WINDOW_MS / DAY_MS} days.")
    }

    fun restore(id: String): String? {
        val p = store.project(id) ?: return "Project not found"
        if (p.deletedAt == null) return null
        if (store.projectByName(p.name) != null) return "Another project is now named '${p.name}'"
        store.updateProject(p.copy(deletedAt = null, updatedAt = System.currentTimeMillis()))
        events.info(id, "project_restored", "Restored '${p.name}' from the trash")
        return null
    }

    /** Permanently deletes a trashed project and all of its files. Irreversible. */
    fun purge(id: String) {
        val p = store.project(id) ?: return
        require(p.deletedAt != null) { "Only trashed projects can be purged" }
        FileOps.deleteTree(paths.root(id))
        FileOps.deleteTree(paths.tmp(id).parentFile ?: paths.tmp(id))
        store.purgeProject(id)
        events.warn(null, "project_purged", "Permanently deleted '${p.name}'")
    }

    /** Purges trashed projects whose recovery window has elapsed. */
    fun purgeExpired(now: Long = System.currentTimeMillis()): Int {
        val expired = store.trashedProjects().filter { (it.deletedAt ?: now) + RECOVERY_WINDOW_MS < now }
        expired.forEach { purge(it.id) }
        return expired.size
    }

    // region configuration

    fun readManifestText(id: String): String? = File(paths.source(id), MANIFEST).takeIf { it.isFile }?.readText()

    fun parseManifest(id: String): ManifestParser.Result {
        val text = readManifestText(id) ?: return ManifestParser.Result.Error(listOf("$MANIFEST not found in the project source"))
        return ManifestParser.parse(text)
    }

    fun writeManifest(id: String, manifest: Manifest) {
        FileOps.writeAtomic(File(paths.source(id), MANIFEST), ManifestParser.encode(manifest).toByteArray())
    }

    fun env(id: String): List<EnvVar> = store.env(id)
    fun setEnv(id: String, name: String, value: String) {
        require(ENV_NAME.matches(name)) { "Invalid variable name" }
        store.setEnv(id, name, value)
    }
    fun deleteEnv(id: String, name: String) = store.deleteEnv(id, name)

    fun secretNames(id: String): List<Pair<String, Long>> = secrets.list(id).filterNot { secrets.isReserved(it.first) }
    fun setSecret(id: String, name: String, value: String) {
        require(ENV_NAME.matches(name)) { "Invalid secret name" }
        secrets.put(id, name, value)
        events.info(id, "secret_set", "Secret $name updated")
    }
    fun deleteSecret(id: String, name: String) {
        secrets.delete(id, name)
        events.info(id, "secret_deleted", "Secret $name deleted")
    }

    /** One entry chosen for import from a `.env` file. */
    data class EnvChoice(val name: String, val value: String, val asSecret: Boolean)

    /**
     * Applies entries from a `.env` import. A name becomes either an environment variable or a
     * secret, never both: an existing entry of the other kind with the same name is removed, so
     * there is never doubt about which value the workload receives. Returns (variables, secrets).
     */
    fun applyEnvImport(id: String, choices: List<EnvChoice>): Pair<Int, Int> {
        val existingSecrets = secretNames(id).map { it.first }.toSet()
        val existingEnv = store.env(id).map { it.name }.toSet()
        var envCount = 0
        var secretCount = 0
        for (c in choices) {
            require(ENV_NAME.matches(c.name)) { "Invalid name ${c.name}" }
            if (c.asSecret) {
                secrets.put(id, c.name, c.value)
                if (c.name in existingEnv) store.deleteEnv(id, c.name)
                secretCount++
            } else {
                store.setEnv(id, c.name, c.value)
                if (c.name in existingSecrets) secrets.delete(id, c.name)
                envCount++
            }
        }
        // One summary event; values never appear in events.
        events.info(id, "env_imported", "Imported $envCount environment variable(s) and $secretCount secret(s) from a .env file")
        return envCount to secretCount
    }

    // endregion

    // region source files (simple editor support)

    fun listSourceFiles(id: String): List<String> {
        val dir = paths.source(id)
        if (!dir.isDirectory) return emptyList()
        val base = dir.canonicalFile
        return dir.walkTopDown()
            .onEnter { it.name !in FileOps.SNAPSHOT_EXCLUDES }
            .filter { it.isFile }
            .map { it.canonicalFile.relativeTo(base).invariantSeparatorsPath }
            .sorted()
            .toList()
    }

    fun readSourceFile(id: String, rel: String): String? {
        val f = resolveSource(id, rel) ?: return null
        if (!f.isFile || f.length() > MAX_EDITABLE_BYTES) return null
        return f.readText()
    }

    fun writeSourceFile(id: String, rel: String, content: String) {
        val f = resolveSource(id, rel) ?: throw IllegalArgumentException("Invalid path")
        FileOps.writeAtomic(f, content.toByteArray())
    }

    fun deleteSourceFile(id: String, rel: String) {
        resolveSource(id, rel)?.takeIf { it.isFile }?.delete()
    }

    private fun resolveSource(id: String, rel: String): File? {
        if (rel.isBlank() || rel.startsWith("/") || rel.split('/').any { it == ".." }) return null
        val dir = paths.source(id)
        val f = File(dir, rel)
        return f.takeIf { FileOps.isInside(dir, it) }
    }

    // endregion

    /** Picks a loopback port not declared by any other project. */
    fun nextFreePort(): Int {
        val used = store.projects(includeDeleted = true).flatMap { p ->
            (ManifestParser.parse(readManifestText(p.id) ?: "") as? ManifestParser.Result.Ok)?.manifest?.ports?.map { it.port } ?: emptyList()
        }.toSet()
        var port = FIRST_PORT
        while (port in used) port++
        return port
    }

    private fun ensureManifest(dir: File, name: String) {
        val manifest = File(dir, MANIFEST)
        if (manifest.exists()) return
        // Infer a minimal manifest for plain Python projects so they can be deployed right away.
        val entry = listOf("main.py", "app.py", "bot.py", "server.py", "run.py").firstOrNull { File(dir, it).isFile }
            ?: throw ImportRejected("No $MANIFEST and no main.py/app.py found. Add a $MANIFEST to tell PocketHost how to run it.")
        manifest.writeText("name: $name\nruntime: python\nentrypoint: $entry\n")
    }

    companion object {
        const val MANIFEST = "pockethost.yaml"
        const val FIRST_PORT = 8100
        const val DAY_MS = 24L * 60 * 60 * 1000
        const val RECOVERY_WINDOW_MS = 7 * DAY_MS
        const val MAX_EDITABLE_BYTES = 512L * 1024
        private val NAME = Regex("^[a-z0-9]([a-z0-9-]{0,38}[a-z0-9])?$")
        private val ENV_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
    }
}
