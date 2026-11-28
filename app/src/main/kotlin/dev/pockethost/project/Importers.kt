package dev.pockethost.project

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/** Thrown when an import is refused for safety reasons. The message is shown to the user. */
class ImportRejected(message: String) : Exception(message)

/**
 * Safe ZIP extraction.
 *
 * Defends against path traversal ("zip slip"), absolute paths, and decompression bombs by capping
 * entry count, single-file size, and total extracted size. If every entry shares one top-level
 * directory (as in GitHub source archives), that directory is stripped.
 */
object ZipImporter {
    const val MAX_ENTRIES = 20_000
    const val MAX_FILE_BYTES = 200L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 512L * 1024 * 1024

    fun extract(input: InputStream, dest: File): Int {
        // Extract to a staging directory first, then decide whether to strip a top-level folder.
        val staging = File(dest.parentFile, "${dest.name}.import")
        FileOps.deleteTree(staging)
        staging.mkdirs()
        var entries = 0
        var total = 0L
        try {
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries++
                    if (entries > MAX_ENTRIES) throw ImportRejected("Archive has more than $MAX_ENTRIES entries")
                    val name = entry.name.replace('\\', '/')
                    if (name.startsWith("/") || name.split('/').any { it == ".." }) {
                        throw ImportRejected("Archive entry '$name' tries to escape the project folder")
                    }
                    val out = File(staging, name)
                    if (!FileOps.isInside(staging, out)) throw ImportRejected("Archive entry '$name' is outside the project folder")
                    if (entry.isDirectory) {
                        out.mkdirs()
                        continue
                    }
                    out.parentFile?.mkdirs()
                    var fileBytes = 0L
                    out.outputStream().use { os ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            val r = zip.read(buf)
                            if (r == -1) break
                            fileBytes += r
                            total += r
                            if (fileBytes > MAX_FILE_BYTES) throw ImportRejected("'$name' is larger than ${MAX_FILE_BYTES / (1024 * 1024)} MB")
                            if (total > MAX_TOTAL_BYTES) throw ImportRejected("Archive expands to more than ${MAX_TOTAL_BYTES / (1024 * 1024)} MB")
                            os.write(buf, 0, r)
                        }
                    }
                }
            }
            val root = singleTopLevelDir(staging) ?: staging
            dest.mkdirs()
            return FileOps.copyTree(root, dest)
        } finally {
            FileOps.deleteTree(staging)
        }
    }

    private fun singleTopLevelDir(dir: File): File? {
        val children = dir.listFiles()?.filter { it.name != "__MACOSX" } ?: return null
        return children.singleOrNull()?.takeIf { it.isDirectory }
    }
}

/**
 * Copies a folder the user picked through the Storage Access Framework into app storage. PocketHost
 * never keeps a persistent grant to shared storage; it copies once and runs only the private copy.
 */
object DocumentTreeImporter {
    const val MAX_FILES = 20_000

    fun copy(resolver: ContentResolver, treeUri: Uri, dest: File): Int {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        dest.mkdirs()
        var count = 0
        fun walk(docId: String, target: File, depth: Int) {
            if (depth > 32) throw ImportRejected("Folder nesting is too deep")
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            resolver.query(
                children,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                ),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val childId = c.getString(0)
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2)
                    if (name in FileOps.SNAPSHOT_EXCLUDES || name.contains('/') || name == "." || name == "..") continue
                    val out = File(target, name)
                    if (!FileOps.isInside(dest, out)) continue
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        out.mkdirs()
                        walk(childId, out, depth + 1)
                    } else {
                        count++
                        if (count > MAX_FILES) throw ImportRejected("Folder has more than $MAX_FILES files")
                        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                        resolver.openInputStream(uri)?.use { input -> out.outputStream().use { input.copyTo(it) } }
                    }
                }
            }
        }
        walk(rootDocId, dest, 0)
        return count
    }
}
