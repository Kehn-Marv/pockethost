package dev.pockethost.core.dataimport

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/** The input was refused for safety or format reasons. The message is shown to the user. */
class ImportProblem(message: String) : IOException(message)

/**
 * Extracts data a user brings (a ZIP or tar archive, or a single file) into a staging directory.
 *
 * Archives are untrusted input. Every entry path is normalised and checked, so nothing can be
 * written outside the staging directory: absolute paths, `..` segments and drive letters reject
 * the whole archive. Symbolic links, hard links and device files are never created; they are
 * skipped and reported. Total size and entry count are capped by the caller, which bases the size
 * cap on free storage, so a decompression bomb stops before it fills the phone.
 *
 * Nothing here touches live data: callers extract into a fresh staging directory and only switch it
 * in after checking it.
 */
object ArchiveExtractor {

    enum class Kind { ZIP, TAR_GZ, TAR, SINGLE_FILE }

    data class Options(
        /** Maximum bytes to write. */
        val maxBytes: Long,
        val maxEntries: Int = 200_000,
        /**
         * If the archive's only top-level entry is a directory with one of these names, its contents
         * become the top level (so zipping a `data/` folder imports what is inside it).
         */
        val unwrapNames: Set<String> = emptySet(),
        /** Name used for a single (non-archive) file. */
        val singleFileName: String = "imported-file",
        /** Called regularly with the bytes written so far. */
        val onProgress: (Long) -> Unit = {},
        /** Called between chunks; throw from it to cancel. */
        val checkpoint: () -> Unit = {},
    )

    data class Skipped(val path: String, val reason: String)

    data class Report(
        val kind: Kind,
        val files: Int,
        val directories: Int,
        val bytes: Long,
        val skipped: List<Skipped>,
        /** The top-level folder that was unwrapped, if any. */
        val unwrapped: String?,
        /** Up to 20 top-level names after unwrapping; directories end with "/". */
        val topLevel: List<String>,
    )

    /** Opens [raw] and works out what it is from its first bytes (never from the file name). */
    fun open(raw: InputStream): Pair<Kind, InputStream> {
        val buffered = BufferedInputStream(raw, 1 shl 16)
        buffered.mark(PEEK_LIMIT)
        val head = readUpTo(buffered, 512)
        buffered.reset()
        return when {
            isZip(head) -> Kind.ZIP to buffered
            head.size >= 2 && head[0] == 0x1f.toByte() && head[1] == 0x8b.toByte() -> {
                buffered.mark(PEEK_LIMIT)
                val inner = runCatching { readUpTo(GZIPInputStream(buffered, 512), 512) }.getOrNull()
                buffered.reset()
                if (inner != null && TarReader.looksLikeTar(inner)) {
                    Kind.TAR_GZ to GZIPInputStream(buffered, 1 shl 16)
                } else {
                    Kind.SINGLE_FILE to buffered // a gzip file that is not a tar archive is kept as it is
                }
            }
            TarReader.looksLikeTar(head) -> Kind.TAR to buffered
            else -> Kind.SINGLE_FILE to buffered
        }
    }

    /** Extracts [input] (as returned by [open]) into [staging], which must exist and be empty. */
    fun extract(kind: Kind, input: InputStream, staging: Path, options: Options): Report {
        require(Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS)) { "staging directory missing" }
        val sink = Sink(staging, options)
        try {
            when (kind) {
                Kind.ZIP -> ZipInputStream(input).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        sink.entry(entry.name, if (entry.isDirectory) TarReader.Type.DIRECTORY else TarReader.Type.FILE, zip, entry.lastModifiedTime?.toMillis()?.div(1000))
                    }
                }
                Kind.TAR, Kind.TAR_GZ -> input.use { stream ->
                    val tar = TarReader(stream)
                    while (true) {
                        val entry = tar.next() ?: break
                        sink.entry(entry.name, entry.type, tar.data, entry.modifiedEpochSeconds)
                    }
                }
                Kind.SINGLE_FILE -> input.use { stream ->
                    sink.entry(sanitizeFileName(options.singleFileName), TarReader.Type.FILE, stream, null)
                }
            }
        } catch (e: java.util.zip.ZipException) {
            throw ImportProblem("The ZIP file is damaged or uses an unsupported format: ${e.message}")
        } catch (e: TarReader.TarFormatException) {
            throw ImportProblem(e.message ?: "The tar archive is damaged")
        } catch (e: java.io.EOFException) {
            throw ImportProblem("The file ends unexpectedly; it may be incomplete")
        }
        val unwrapped = if (kind == Kind.SINGLE_FILE) null else unwrap(staging, options.unwrapNames)
        val top = (staging.toFile().listFiles() ?: emptyArray())
            .map { f -> f.name + if (Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)) "/" else "" }
            .sorted()
            .take(20)
        return Report(kind, sink.files, sink.directories, sink.bytes, sink.skipped, unwrapped, top)
    }

    /**
     * Turns an archive entry name into a safe relative path, or null for entries that carry
     * nothing (such as `./`). Throws [ImportProblem] for anything that tries to leave the staging
     * directory.
     */
    fun safeRelativePath(raw: String): String? {
        if (raw.contains('\u0000')) throw ImportProblem("An archive entry name contains a NUL character")
        val name = raw.replace('\\', '/')
        if (name.startsWith("/") || DRIVE.containsMatchIn(name)) {
            throw ImportProblem("Archive entry '$raw' uses an absolute path; PocketHost only imports relative paths")
        }
        val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) throw ImportProblem("Archive entry '$raw' tries to escape the data folder (it contains '..')")
        if (parts.isEmpty()) return null
        if (parts.any { it.toByteArray(Charsets.UTF_8).size > 255 }) throw ImportProblem("Archive entry '$raw' has a name longer than 255 bytes")
        val joined = parts.joinToString("/")
        if (joined.length > 1024) throw ImportProblem("Archive entry path is longer than 1024 characters")
        return joined
    }

    /** A single file name safe for this filesystem; never a path. */
    fun sanitizeFileName(raw: String): String {
        val base = raw.replace('\\', '/').substringAfterLast('/')
            .filter { it != '\u0000' && !it.isISOControl() }
            .trim()
            .take(200)
        return if (base.isEmpty() || base == "." || base == "..") "imported-file" else base
    }

    fun isZip(head: ByteArray): Boolean =
        head.size >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
            ((head[2] == 3.toByte() && head[3] == 4.toByte()) || (head[2] == 5.toByte() && head[3] == 6.toByte()) || (head[2] == 7.toByte() && head[3] == 8.toByte()))

    private class Sink(private val staging: Path, private val options: Options) {
        var files = 0
        var directories = 0
        var bytes = 0L
        var entries = 0
        val skipped = mutableListOf<Skipped>()
        private var lastProgress = 0L
        private val buf = ByteArray(1 shl 16)

        fun entry(rawName: String, type: TarReader.Type, data: InputStream, mtimeSeconds: Long?) {
            options.checkpoint()
            entries++
            if (entries > options.maxEntries) throw ImportProblem("The archive has more than ${options.maxEntries} entries")
            val rel = safeRelativePath(rawName) ?: return
            if (isJunk(rel)) return
            when (type) {
                TarReader.Type.SYMLINK -> { skipped += Skipped(rel, "symbolic link"); return }
                TarReader.Type.HARDLINK -> { skipped += Skipped(rel, "hard link"); return }
                TarReader.Type.SPECIAL -> { skipped += Skipped(rel, "device or pipe"); return }
                else -> Unit
            }
            val target = staging.resolve(rel).normalize()
            if (!target.startsWith(staging) || target == staging) throw ImportProblem("Archive entry '$rawName' is outside the data folder")
            try {
                if (type == TarReader.Type.DIRECTORY) {
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                        throw ImportProblem("'$rel' is both a file and a folder in the archive")
                    }
                    Files.createDirectories(target)
                    directories++
                    return
                }
                Files.createDirectories(target.parent)
                if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) throw ImportProblem("'$rel' is both a file and a folder in the archive")
                val isNew = !Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                Files.newOutputStream(target, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use { out ->
                    while (true) {
                        val n = data.read(buf)
                        if (n == -1) break
                        bytes += n
                        if (bytes > options.maxBytes) {
                            throw ImportProblem("The data is larger than the space PocketHost can use for it (${human(options.maxBytes)}). Free up storage and try again.")
                        }
                        out.write(buf, 0, n)
                        if (bytes - lastProgress >= PROGRESS_STEP) {
                            lastProgress = bytes
                            options.onProgress(bytes)
                            options.checkpoint()
                        }
                    }
                }
                mtimeSeconds?.takeIf { it > 0 }?.let { runCatching { Files.setLastModifiedTime(target, FileTime.fromMillis(it * 1000)) } }
                if (isNew) files++
                options.onProgress(bytes)
            } catch (e: FileAlreadyExistsException) {
                throw ImportProblem("'$rel' conflicts with another entry in the archive")
            }
        }

        private fun isJunk(rel: String): Boolean =
            rel == "__MACOSX" || rel.startsWith("__MACOSX/") || rel.substringAfterLast('/') == ".DS_Store"
    }

    /** If [staging] holds exactly one directory named in [names], moves its contents up. */
    private fun unwrap(staging: Path, names: Set<String>): String? {
        if (names.isEmpty()) return null
        val only = (staging.toFile().listFiles() ?: emptyArray()).singleOrNull()?.toPath() ?: return null
        if (!Files.isDirectory(only, LinkOption.NOFOLLOW_LINKS) || only.fileName.toString() !in names) return null
        val holder = staging.resolveSibling(staging.fileName.toString() + ".unwrap")
        Files.move(only, holder)
        Files.delete(staging)
        Files.move(holder, staging)
        return only.fileName.toString()
    }

    private fun readUpTo(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r == -1) break
            off += r
        }
        return out.copyOf(off)
    }

    internal fun human(b: Long): String = when {
        b < 1024L * 1024 -> "${b / 1024} KB"
        b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / (1024.0 * 1024))
        else -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
    }

    private const val PEEK_LIMIT = 1 shl 20
    private const val PROGRESS_STEP = 1L shl 20
    private val DRIVE = Regex("^[A-Za-z]:")
}
