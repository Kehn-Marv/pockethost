package dev.pockethost.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import dev.pockethost.ProjectLocks
import dev.pockethost.core.dataimport.ArchiveExtractor
import dev.pockethost.core.dataimport.DirectorySwap
import dev.pockethost.core.dataimport.ImportProblem
import dev.pockethost.core.dataimport.SqliteFiles
import dev.pockethost.core.dataimport.Trees
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.manifest.Manifest
import dev.pockethost.core.manifest.ManifestParser
import dev.pockethost.core.manifest.ManifestValidator
import dev.pockethost.core.reliability.RetryPolicy
import dev.pockethost.core.transfer.ResumableDownloader
import dev.pockethost.data.Store
import dev.pockethost.deploy.DeploymentManager
import dev.pockethost.observability.EventLog
import dev.pockethost.project.FileOps
import dev.pockethost.project.ProjectManager
import dev.pockethost.project.ProjectPaths
import dev.pockethost.resource.DeviceMonitor
import dev.pockethost.service.HostingController
import dev.pockethost.supervisor.Supervisor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

/**
 * Brings existing data into a project's volume, and takes it out again.
 *
 * An import has two phases so the user can see what will happen before anything changes:
 *
 * 1. [stage] copies or extracts the data into a staging directory beside the volumes (never into
 *    the volume), with size limits based on free storage, then checks SQLite databases with the
 *    embedded Python. The result is shown for review.
 * 2. [commit] holds the project (no starts), stops the workload, snapshots the current volume,
 *    merges if asked, switches the staged data in with [DirectorySwap], restarts the workload and
 *    waits for its health check. The snapshot is the "Undo import".
 *
 * Every failure before the switch leaves the live data exactly as it was. A crash during the switch
 * is repaired at the next start by [recoverInterrupted].
 */
class DataImporter(
    private val context: Context,
    private val store: Store,
    private val paths: ProjectPaths,
    private val projects: ProjectManager,
    private val deployments: DeploymentManager,
    private val supervisor: Supervisor,
    private val snapshots: VolumeSnapshots,
    private val checker: SqliteChecker,
    private val device: DeviceMonitor,
    private val events: EventLog,
    private val locks: ProjectLocks,
    private val hosting: HostingController,
    val records: DataRecords,
    private val scope: CoroutineScope,
    private val downloadsDir: File,
) {
    /** https imports follow redirects only while they stay on https. */
    private val httpsDownloader by lazy { ResumableDownloader(ResumableDownloader.strictClient()) }

    /** Plain http is allowed only to this device, so those imports follow no redirect at all. */
    private val loopbackDownloader by lazy { ResumableDownloader(ResumableDownloader.strictClient(followRedirects = false)) }

    enum class Mode { REPLACE, MERGE }

    data class VolumeInfo(val name: String, val mountPath: String?, val files: Int, val bytes: Long)

    sealed interface Source {
        val label: String

        data class Document(val uri: Uri, override val label: String) : Source
        data class Folder(val uri: Uri, override val label: String) : Source
        data class Url(val url: String, val sha256: String?) : Source {
            override val label: String get() = runCatching { java.net.URI(url).host }.getOrNull() ?: url
        }
        data class LocalFile(val file: File, override val label: String = file.name) : Source
    }

    data class Staged(
        val projectId: String,
        val volume: String,
        val dir: File,
        val sourceLabel: String,
        val kind: String,
        val files: Int,
        val bytes: Long,
        val topLevel: List<String>,
        val databases: List<SqliteChecker.Result>,
        val notes: List<String>,
        val warnings: List<String>,
        val errors: List<String>,
        val currentFiles: Int,
        val currentBytes: Long,
    )

    sealed interface State {
        data class Preparing(val volume: String, val label: String, val bytes: Long, val total: Long?, val step: String) : State
        data class Review(val staged: Staged) : State
        data class Applying(val volume: String, val step: String) : State
    }

    private val _states = MutableStateFlow<Map<String, State>>(emptyMap())
    val states: StateFlow<Map<String, State>> = _states.asStateFlow()

    /** One message per finished operation: (projectId, text). */
    private val _results = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 16)
    val results: SharedFlow<Pair<String, String>> = _results.asSharedFlow()

    private val jobs = ConcurrentHashMap<String, Job>()
    private val staging = ConcurrentHashMap<String, File>()
    private val lastMessages = ConcurrentHashMap<String, String>()

    // region volumes

    /** The project's volumes: those its manifest declares, or the default `data` volume. */
    fun volumes(projectId: String, withSizes: Boolean = true): List<VolumeInfo> {
        val declared = manifest(projectId)?.volumes.orEmpty()
        val list = if (declared.isEmpty()) {
            listOf(DeploymentManager.DEFAULT_VOLUME to null)
        } else {
            declared.map { it.name to ManifestValidator.normalizeVolumePath(it.path) }
        }
        return list.map { (name, path) ->
            val stats = if (withSizes) Trees.stats(paths.volume(projectId, name).toPath()) else Trees.Stats(0, 0)
            VolumeInfo(name, path, stats.files, stats.bytes)
        }
    }

    private fun manifest(projectId: String): Manifest? {
        val active = store.project(projectId)?.activeDeploymentId?.let { deployments.get(it) }?.let { deployments.manifestOf(it) }
        return active ?: (projects.parseManifest(projectId) as? ManifestParser.Result.Ok)?.manifest
    }

    // endregion

    // region staging

    /** Starts staging an import. Returns a reason if it cannot start, null if it started. */
    fun stage(projectId: String, volume: String, source: Source): String? {
        if (_states.value[projectId] != null) return "An import for this project is already in progress"
        if (volumes(projectId, withSizes = false).none { it.name == volume }) return "This project has no volume named '$volume'"
        setState(projectId, State.Preparing(volume, source.label, 0, null, "Starting"))
        jobs[projectId] = scope.launch {
            try {
                val staged = prepare(projectId, volume, source)
                setState(projectId, State.Review(staged))
            } catch (e: CancellationException) {
                discardStaging(projectId)
                clearState(projectId)
                throw e
            } catch (e: Exception) {
                discardStaging(projectId)
                finish(projectId, "Import failed: ${friendly(e)}")
            }
        }
        return null
    }

    /** Stages an import and waits for it (for tests and callers that are already off the UI). */
    suspend fun stageAndWait(projectId: String, volume: String, source: Source): Staged {
        stage(projectId, volume, source)?.let { throw ImportProblem(it) }
        jobs[projectId]?.join()
        return (_states.value[projectId] as? State.Review)?.staged ?: throw ImportProblem(lastMessages[projectId] ?: "Staging did not produce a result")
    }

    /** Cancels a running staging step, or discards a staged import that is waiting for review. */
    fun cancel(projectId: String) {
        when (_states.value[projectId]) {
            is State.Preparing -> jobs[projectId]?.cancel()
            is State.Review -> {
                discardStaging(projectId)
                clearState(projectId)
            }
            else -> Unit
        }
    }

    private suspend fun prepare(projectId: String, volume: String, source: Source): Staged {
        val job = coroutineContext[Job]
        val volumeDir = paths.volume(projectId, volume)
        val current = Trees.stats(volumeDir.toPath())
        val free = device.storage().freeBytes
        // Room for the new data, a snapshot of the current data, and a reserve for the phone itself.
        val budget = free - RESERVE_BYTES - current.bytes
        if (budget <= 0) {
            throw ImportProblem(
                "Not enough free storage: ${fmt(free)} is free. PocketHost keeps ${fmt(RESERVE_BYTES)} free for the phone " +
                    "and needs room for a snapshot of the current data (${fmt(current.bytes)}).",
            )
        }
        val dir = DirectorySwap(paths.root(projectId).toPath()).newStagingDir("import").toFile()
        staging[projectId] = dir
        val unwrapNames = buildSet {
            add(volume)
            manifest(projectId)?.volumes?.firstOrNull { it.name == volume }?.let { v ->
                ManifestValidator.normalizeVolumePath(v.path).substringAfterLast('/').takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }
        var total: Long? = null
        var step = "Copying"
        // Picker URIs end in an opaque document ID (for example msf:1000000035); show the file or
        // folder name the provider reports instead.
        var label = source.label
        val progress: (Long) -> Unit = { bytes -> setState(projectId, State.Preparing(volume, label, bytes, total, step)) }
        val options = { name: String ->
            ArchiveExtractor.Options(
                maxBytes = budget,
                unwrapNames = unwrapNames,
                singleFileName = name,
                onProgress = progress,
                checkpoint = { job?.ensureActive() },
            )
        }

        val extracted: Extracted = when (source) {
            is Source.Folder -> {
                folderName(source.uri)?.let { label = it }
                copyFolder(source.uri, dir.toPath(), budget, progress) { job?.ensureActive() }
            }
            is Source.Document -> {
                val (name, size) = describeDocument(source.uri)
                name?.takeIf { it.isNotBlank() }?.let { label = it }
                if (size != null && size > budget) throw ImportProblem("The file is ${fmt(size)}, more than the ${fmt(budget)} PocketHost can use for it. Free up storage and try again.")
                total = size
                val raw = context.contentResolver.openInputStream(source.uri) ?: throw ImportProblem("Could not open the selected file")
                fromStream(raw, dir.toPath(), options(name ?: "imported-file"))
            }
            is Source.LocalFile -> fromStream(source.file.inputStream(), dir.toPath(), options(source.file.name))
            is Source.Url -> {
                step = "Downloading"
                val file = download(projectId, volume, source, budget)
                try {
                    step = "Extracting"
                    total = file.length()
                    val name = ArchiveExtractor.sanitizeFileName(java.net.URI(source.url).path?.substringAfterLast('/').orEmpty().ifBlank { "download" })
                    fromStream(file.inputStream(), dir.toPath(), options(name))
                } finally {
                    file.delete()
                }
            }
        }

        setState(projectId, State.Preparing(volume, label, extracted.bytes, extracted.bytes, "Checking databases"))
        val notes = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val errors = mutableListOf<String>()
        extracted.unwrapped?.let { notes += "Imported the contents of the archive's '$it/' folder" }
        if (extracted.skipped.isNotEmpty()) {
            warnings += "Skipped ${extracted.skipped.size} link(s) or special file(s), which PocketHost never creates: " +
                extracted.skipped.take(5).joinToString { it.path } + if (extracted.skipped.size > 5) ", …" else ""
        }
        val scan = SqliteFiles.scan(dir.toPath())
        if (scan.removedShm.isNotEmpty()) notes += "Removed ${scan.removedShm.size} SQLite -shm file(s); SQLite recreates them"
        for (db in scan.databases.filter { it.walPresent || it.journalPresent }) {
            val side = if (db.walPresent) "-wal" else "-journal"
            warnings += "${db.relative} came with its $side file, so it was probably copied while the old app had it open. " +
                "If the data looks old or wrong, copy it again with: sqlite3 ${db.relative.substringAfterLast('/')} \".backup export.db\""
        }
        val checks = if (scan.databases.isEmpty()) {
            emptyList()
        } else {
            try {
                checker.check(dir, scan.databases.map { it.path.toFile() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warnings += "Could not check the SQLite databases: ${e.message}"
                emptyList()
            }
        }
        checks.filter { it.ok == false }.forEach { errors += "${it.relative} is damaged or unreadable: ${it.detail}" }
        checks.filter { it.ok == null }.forEach { warnings += "${it.relative}: ${it.detail}" }
        val after = Trees.stats(dir.toPath())
        if (after.files == 0 && extracted.directories == 0) errors += "There is nothing to import: it contains no files"

        return Staged(
            projectId = projectId, volume = volume, dir = dir, sourceLabel = label, kind = extracted.kind,
            files = after.files, bytes = after.bytes, topLevel = extracted.topLevel, databases = checks,
            notes = notes, warnings = warnings, errors = errors, currentFiles = current.files, currentBytes = current.bytes,
        )
    }

    private data class Extracted(
        val kind: String,
        val files: Int,
        val directories: Int,
        val bytes: Long,
        val skipped: List<ArchiveExtractor.Skipped>,
        val unwrapped: String?,
        val topLevel: List<String>,
    )

    private fun fromStream(raw: InputStream, dir: Path, options: ArchiveExtractor.Options): Extracted {
        val (kind, stream) = ArchiveExtractor.open(raw)
        val r = stream.use { ArchiveExtractor.extract(kind, it, dir, options) }
        val label = when (kind) {
            ArchiveExtractor.Kind.ZIP -> "ZIP archive"
            ArchiveExtractor.Kind.TAR_GZ -> "tar.gz archive"
            ArchiveExtractor.Kind.TAR -> "tar archive"
            ArchiveExtractor.Kind.SINGLE_FILE -> "single file"
        }
        return Extracted(label, r.files, r.directories, r.bytes, r.skipped, r.unwrapped, r.topLevel)
    }

    /** Copies a folder picked through the Storage Access Framework, with the same limits as archives. */
    private fun copyFolder(treeUri: Uri, dest: Path, budget: Long, progress: (Long) -> Unit, checkpoint: () -> Unit): Extracted {
        val resolver = context.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        var files = 0
        var dirs = 0
        var bytes = 0L
        var entries = 0
        val buf = ByteArray(1 shl 16)
        fun walk(docId: String, target: Path, depth: Int) {
            if (depth > 64) throw ImportProblem("The folder is nested more than 64 levels deep")
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    checkpoint()
                    entries++
                    if (entries > MAX_ENTRIES) throw ImportProblem("The folder has more than $MAX_ENTRIES entries")
                    val name = ArchiveExtractor.sanitizeFileName(c.getString(1) ?: continue)
                    if (name == ".DS_Store" || name == "__MACOSX") continue
                    val out = target.resolve(name).normalize()
                    if (!out.startsWith(dest)) continue
                    val childId = c.getString(0)
                    if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        Files.createDirectories(out)
                        dirs++
                        walk(childId, out, depth + 1)
                    } else {
                        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        resolver.openInputStream(uri)?.use { input ->
                            Files.newOutputStream(out).use { os ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n == -1) break
                                    bytes += n
                                    if (bytes > budget) throw ImportProblem("The folder is larger than the ${fmt(budget)} PocketHost can use for it. Free up storage and try again.")
                                    os.write(buf, 0, n)
                                }
                            }
                        }
                        files++
                        progress(bytes)
                    }
                }
            }
        }
        walk(rootId, dest, 0)
        val top = (dest.toFile().listFiles() ?: emptyArray()).map { it.name + if (it.isDirectory) "/" else "" }.sorted().take(20)
        return Extracted("folder", files, dirs, bytes, emptyList(), null, top)
    }

    private suspend fun download(projectId: String, volume: String, src: Source.Url, budget: Long): File {
        val uri = runCatching { java.net.URI(src.url.trim()) }.getOrNull() ?: throw ImportProblem("That is not a valid URL")
        val host = uri.host ?: throw ImportProblem("Enter a full URL, such as https://example.com/data.zip")
        val local = host == "127.0.0.1" || host == "localhost"
        if (uri.rawUserInfo != null) throw ImportProblem("Put credentials somewhere else; the URL must not contain a user name or password")
        if (uri.scheme != "https" && !(uri.scheme == "http" && local)) throw ImportProblem("Use an https:// URL")
        val sha = src.sha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (sha != null && !Regex("^[0-9a-f]{64}$").matches(sha)) throw ImportProblem("The SHA-256 must be 64 hexadecimal characters")
        val dest = File(downloadsDir, "import-" + FileOps.sha256(src.url.trim()).take(16))
        val job = coroutineContext[Job]
        val policy = RetryPolicy(maxAttempts = 4, baseDelayMillis = 1_000, maxDelayMillis = 8_000)
        val downloader = if (uri.scheme == "https") httpsDownloader else loopbackDownloader
        var attempt = 0
        while (true) {
            attempt++
            try {
                downloader.download(src.url.trim(), dest, expectedSha256 = sha, maxBytes = budget) { done, total ->
                    job?.ensureActive()
                    setState(projectId, State.Preparing(volume, src.label, done, total, "Downloading"))
                }
                return dest
            } catch (e: ResumableDownloader.DownloadException) {
                if (e.message?.startsWith("redirect") == true) {
                    throw ImportProblem("The download failed: ${e.message}. PocketHost follows a redirect only from https to https; use the final URL instead.")
                }
                if (!e.category.isRetryable) throw ImportProblem("The download failed: ${e.message}")
                val wait = policy.delayFor(attempt) ?: throw ImportProblem("The download was interrupted (${e.message}). Import again to resume where it stopped.")
                delay(wait)
            }
        }
    }

    /** The display name of a folder picked with the Storage Access Framework, if the provider gives one. */
    private fun folderName(treeUri: Uri): String? = runCatching {
        val doc = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        context.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }.getOrNull()

    private fun describeDocument(uri: Uri): Pair<String?, Long?> = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (!c.moveToFirst()) null else c.getString(0) to (if (c.isNull(1)) null else c.getLong(1))
        }
    }.getOrNull() ?: (uri.lastPathSegment to null)

    // endregion

    // region commit, undo and restore

    /** Applies the staged import waiting for review. Returns a reason if it cannot start. */
    fun commit(projectId: String, mode: Mode): String? {
        val staged = (_states.value[projectId] as? State.Review)?.staged ?: return "There is no import waiting for review"
        if (staged.errors.isNotEmpty()) return "This import has problems that must be fixed first"
        setState(projectId, State.Applying(staged.volume, "Starting"))
        jobs[projectId] = scope.launch {
            val message = try {
                locks.tryRun(projectId, "a data import") { apply(staged, mode) }
                    ?: run {
                        // Busy: keep the staged import so the user can try again.
                        setState(projectId, State.Review(staged))
                        val busy = "Wait until ${locks.holder(projectId) ?: "the current operation"} finishes, then import again"
                        lastMessages[projectId] = busy
                        _results.emit(projectId to busy)
                        return@launch
                    }
            } catch (e: Exception) {
                "Import failed: ${friendly(e)}"
            }
            finish(projectId, message)
        }
        return null
    }

    /** Commits and waits (tests and non-UI callers). Returns the result message. */
    suspend fun commitAndWait(projectId: String, mode: Mode): String {
        commit(projectId, mode)?.let { throw ImportProblem(it) }
        jobs[projectId]?.join()
        return lastMessages[projectId] ?: "done"
    }

    /** The message of the last finished operation for [projectId] (tests). */
    fun lastMessage(projectId: String): String? = lastMessages[projectId]

    private suspend fun finish(projectId: String, message: String) {
        lastMessages[projectId] = message
        clearState(projectId)
        _results.emit(projectId to message)
    }

    private suspend fun apply(s: Staged, mode: Mode): String {
        val pid = s.projectId
        val volumeDir = paths.volume(pid, s.volume)
        val current = Trees.stats(volumeDir.toPath())
        val free = device.storage().freeBytes
        val needed = current.bytes + RESERVE_BYTES
        if (free < needed) {
            discardStaging(pid)
            return "Import cancelled: there is not enough free storage for a snapshot of the current data (${fmt(current.bytes)}); ${fmt(free)} is free"
        }
        var switched = false
        var kept = 0
        val wasActive = isActive(pid)
        try {
            supervisor.withStartsHeld(pid) {
                if (wasActive) {
                    setState(pid, State.Applying(s.volume, "Stopping the app"))
                    supervisor.stop(pid, userInitiated = false, reason = "Stopped for a data import")
                }
                setState(pid, State.Applying(s.volume, "Taking a snapshot of the current data"))
                val snap = snapshots.create(pid, note = "Before importing data into '${s.volume}'", volume = s.volume, automatic = true)
                if (mode == Mode.MERGE) {
                    setState(pid, State.Applying(s.volume, "Merging with the current data"))
                    kept = Trees.fillMissing(volumeDir.toPath(), s.dir.toPath())
                }
                setState(pid, State.Applying(s.volume, "Switching to the imported data"))
                DirectorySwap(paths.root(pid).toPath()).replace(volumeDir.toPath(), s.dir.toPath())
                switched = true
                staging.remove(pid)
                val after = Trees.stats(volumeDir.toPath())
                records.saveImport(pid, DataRecords.ImportRecord(s.volume, snap.id, System.currentTimeMillis(), after.files, after.bytes, mode.name, s.sourceLabel))
                events.info(
                    pid, "data_imported",
                    "Imported ${after.files} files (${fmt(after.bytes)}) into volume '${s.volume}' from ${s.sourceLabel} (${mode.name.lowercase()})" +
                        if (mode == Mode.MERGE) "; kept $kept existing files" else "; the previous data is in snapshot ${snap.id}",
                )
            }
        } catch (e: Exception) {
            if (!switched) discardStaging(pid)
            if (wasActive && !isActive(pid)) restart(pid, "Restarted after a data import that did not complete")
            throw ImportProblem((if (switched) "" else "Your data was not changed. ") + friendly(e))
        }
        val summary = "Imported into '${s.volume}'" + if (mode == Mode.MERGE) " (merged, kept $kept existing files)" else ""
        if (wasActive) setState(pid, State.Applying(s.volume, "Starting the app again"))
        return if (wasActive) summary + restart(pid, "Restarted after a data import") else "$summary. Start the project to use it."
    }

    /** Undoes the last import by restoring the snapshot taken just before it. */
    fun undoImport(projectId: String): String? {
        val rec = records.lastImport(projectId) ?: return "There is no import to undo"
        if (snapshots.get(projectId, rec.snapshotId) == null) return "The snapshot taken before that import was deleted, so it cannot be undone"
        return restoreSnapshot(projectId, rec.snapshotId, "Undid the import into '${rec.volume}'") { records.clearImport(projectId) }
    }

    /** Restores the data from before a deploy that was rolled back. */
    fun restoreFromOffer(projectId: String): String? {
        val offer = records.restoreOffer(projectId) ?: return "There is nothing to restore"
        if (snapshots.get(projectId, offer.snapshotId) == null) {
            records.clearRestoreOffer(projectId)
            return "The snapshot from before the deploy was deleted"
        }
        return restoreSnapshot(projectId, offer.snapshotId, "Restored the data from before v${offer.failedVersion} was deployed") { records.clearRestoreOffer(projectId) }
    }

    /**
     * Restores a snapshot, stopping the workload first and starting it again afterwards if it was
     * running. Returns a reason if it cannot start.
     */
    fun restoreSnapshot(projectId: String, snapshotId: String, label: String = "Restored the data from a snapshot", after: () -> Unit = {}): String? {
        if (_states.value[projectId] != null) return "Wait until the current import finishes"
        setState(projectId, State.Applying("", "Restoring data"))
        jobs[projectId] = scope.launch {
            val message = try {
                locks.tryRun(projectId, "a data restore") {
                    val wasActive = isActive(projectId)
                    var failure: Exception? = null
                    supervisor.withStartsHeld(projectId) {
                        if (wasActive) supervisor.stop(projectId, userInitiated = false, reason = "Stopped to restore data")
                        try {
                            // Fails before the switch, or rolls the switch back: never half-restored.
                            snapshots.restore(projectId, snapshotId)
                            after()
                        } catch (e: Exception) {
                            failure = e
                        }
                    }
                    if (wasActive) setState(projectId, State.Applying("", "Starting the app again"))
                    val tail = if (wasActive) restart(projectId, "Restarted after restoring data") else ""
                    failure?.let { "Restore failed: ${friendly(it)}. Your data was not changed$tail" }
                        ?: (label + tail.ifEmpty { ". A safety snapshot of the replaced data was kept." })
                } ?: "Wait until ${locks.holder(projectId) ?: "the current operation"} finishes"
            } catch (e: Exception) {
                "Restore failed: ${friendly(e)}"
            }
            finish(projectId, message)
        }
        return null
    }

    /** Waits for whatever operation is running for [projectId] (tests). */
    suspend fun awaitIdle(projectId: String) {
        jobs[projectId]?.join()
    }

    private fun isActive(projectId: String): Boolean =
        supervisor.isActive(projectId) || supervisor.snapshot(projectId)?.state?.let { it.isActive || it == WorkloadState.RETRY_WAIT } == true

    /** Starts the workload again and reports how it went, as the end of a sentence. */
    private suspend fun restart(projectId: String, reason: String): String {
        return when (val r = supervisor.start(projectId, hosting.profile.value, reason)) {
            Supervisor.StartResult.Started -> {
                val grace = manifest(projectId)?.health?.gracePeriodSeconds ?: 15
                when (val state = supervisor.awaitSettled(projectId, grace * 1000L + 45_000)) {
                    WorkloadState.RUNNING -> ". The app is running again."
                    else -> ". The app did not become healthy (${state?.name?.lowercase() ?: "unknown"}). If it cannot use this data, undo the import."
                }
            }
            Supervisor.StartResult.AlreadyRunning -> ". The app is running."
            is Supervisor.StartResult.Refused -> ". The app could not be started again: ${r.reason}"
        }
    }

    // endregion

    // region export

    /** Exports one volume as a plain, unencrypted ZIP to [uri]. Returns a reason if it cannot start. */
    fun export(projectId: String, volume: String, uri: Uri): String? {
        if (_states.value[projectId] != null) return "Wait until the current import finishes"
        scope.launch {
            val message = try {
                val out = context.contentResolver.openOutputStream(uri) ?: throw ImportProblem("Could not open the destination")
                val stats = out.use { exportTo(projectId, volume, it) }
                events.info(projectId, "data_exported", "Exported volume '$volume' (${stats.files} files, ${fmt(stats.bytes)}) as an unencrypted ZIP")
                "Exported ${stats.files} files (${fmt(stats.bytes)}). The file is not encrypted."
            } catch (e: Exception) {
                "Export failed: ${friendly(e)}"
            }
            lastMessages[projectId] = message
            _results.emit(projectId to message)
        }
        return null
    }

    /**
     * Writes a ZIP of [volume] to [out]. A running workload is paused during the copy, as for
     * snapshots, so databases are captured consistently.
     */
    fun exportTo(projectId: String, volume: String, out: OutputStream): Trees.Stats {
        val base = paths.volume(projectId, volume).toPath()
        val paused = supervisor.snapshot(projectId)?.state == WorkloadState.RUNNING && supervisor.pause(projectId)
        var files = 0
        var bytes = 0L
        try {
            ZipOutputStream(out.buffered()).use { zip ->
                if (Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
                    Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
                        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                            if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                            val rel = base.relativize(file).toString().replace(File.separatorChar, '/')
                            zip.putNextEntry(ZipEntry(rel).apply { time = attrs.lastModifiedTime().toMillis() })
                            Files.newInputStream(file).use { it.copyTo(zip, 1 shl 16) }
                            zip.closeEntry()
                            files++
                            bytes += attrs.size()
                            return FileVisitResult.CONTINUE
                        }
                    })
                }
            }
        } finally {
            if (paused) supervisor.resume(projectId)
        }
        return Trees.Stats(files, bytes)
    }

    // endregion

    // region recovery

    /**
     * Startup repair: finishes or undoes data switches interrupted by process death and deletes
     * leftover staging from imports that never reached the switch. Must run before any workload
     * starts. Returns the projects that needed attention.
     */
    fun recoverInterrupted(): List<String> {
        val touched = mutableListOf<String>()
        for (root in paths.allProjectRoots()) {
            val actions = runCatching { DirectorySwap(root.toPath()).recover() }.getOrElse { listOf("Could not check interrupted data changes: ${it.message}") }
            if (actions.isEmpty()) continue
            touched += root.name
            actions.forEach { events.warn(root.name, "data_recovered", it) }
        }
        return touched
    }

    // endregion

    private fun discardStaging(projectId: String) {
        staging.remove(projectId)?.let { FileOps.deleteTree(it) }
    }

    private fun setState(projectId: String, state: State) = _states.update { it + (projectId to state) }

    private fun clearState(projectId: String) = _states.update { it - projectId }

    private fun friendly(e: Throwable): String = when (e) {
        is ImportProblem -> e.message ?: "the data was refused"
        is IllegalArgumentException, is IllegalStateException -> e.message ?: e::class.simpleName.orEmpty()
        else -> "${e::class.simpleName}: ${e.message}"
    }

    companion object {
        /** Storage left free for the phone itself after an import and its snapshot. */
        const val RESERVE_BYTES = 256L * 1024 * 1024
        const val MAX_ENTRIES = 200_000

        fun fmt(bytes: Long): String {
            val b = bytes.coerceAtLeast(0)
            return when {
                b < 1024 -> "$b B"
                b < 1024L * 1024 -> "%.1f KB".format(b / 1024.0)
                b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / (1024.0 * 1024))
                else -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
            }
        }
    }
}
