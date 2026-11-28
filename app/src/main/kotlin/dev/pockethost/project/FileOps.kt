package dev.pockethost.project

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * File helpers used by deployments, imports, volumes and backups.
 *
 * Every tree operation here uses `java.nio.file` walks, which do NOT follow symbolic links. That is a
 * data-safety requirement, not a style choice: persistent volumes are symlinked into each
 * deployment's working directory, and a walker that followed links (such as Kotlin's
 * `File.deleteRecursively`) would delete the user's volume contents when an old deployment is
 * removed. Here a symlink is always treated as a leaf: deleting a tree deletes the link, never the
 * link's target.
 */
object FileOps {

    /** Directory names that are never copied into a deployment snapshot. */
    val SNAPSHOT_EXCLUDES = setOf(".git", "__pycache__", ".venv", "venv", "node_modules", ".mypy_cache", ".pytest_cache", ".tmp")

    /** True if [child] resolves to a location inside [parent] (no `..` escapes or symlink tricks). */
    fun isInside(parent: File, child: File): Boolean {
        val p = parent.canonicalFile
        val c = child.canonicalFile
        return c.path == p.path || c.path.startsWith(p.path + File.separator)
    }

    fun isSymlink(file: File): Boolean = Files.isSymbolicLink(file.toPath())

    /**
     * Recursively copies regular files from [from] into [to]. Symlinks and excluded directory names
     * are skipped, so a hostile source tree cannot make the copy read outside itself.
     */
    fun copyTree(from: File, to: File, excludeRelative: Set<String> = emptySet()): Int {
        to.mkdirs()
        val src = from.toPath()
        var files = 0
        Files.walkFileTree(src, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != src) {
                    val rel = src.relativize(dir).toString().replace(File.separatorChar, '/')
                    if (dir.fileName.toString() in SNAPSHOT_EXCLUDES || rel in excludeRelative) return FileVisitResult.SKIP_SUBTREE
                    Files.createDirectories(to.toPath().resolve(src.relativize(dir).toString()))
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile) return FileVisitResult.CONTINUE // skips symlinks and specials
                val rel = src.relativize(file).toString().replace(File.separatorChar, '/')
                if (rel in excludeRelative) return FileVisitResult.CONTINUE
                val target = to.toPath().resolve(src.relativize(file).toString())
                Files.createDirectories(target.parent)
                Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING)
                files++
                return FileVisitResult.CONTINUE
            }
        })
        return files
    }

    /** SHA-256 of every regular file under [dir] (symlinks excluded), sorted by relative path. */
    fun checksums(dir: File): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val base = dir.toPath()
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return out
        Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (d != base && d.fileName.toString() in SNAPSHOT_EXCLUDES) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) {
                    val rel = base.relativize(file).toString().replace(File.separatorChar, '/')
                    out += rel to sha256(file.toFile())
                }
                return FileVisitResult.CONTINUE
            }
        })
        return out.sortedBy { it.first }
    }

    /** One digest summarising a whole checksum list. */
    fun aggregate(checksums: List<Pair<String, String>>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for ((path, sum) in checksums) {
            md.update(path.toByteArray())
            md.update(0)
            md.update(sum.toByteArray())
            md.update('\n'.code.toByte())
        }
        return md.digest().toHex()
    }

    fun sha256(file: File): String = file.inputStream().use { sha256(it) }

    fun sha256(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) {
            val r = input.read(buf)
            if (r == -1) break
            md.update(buf, 0, r)
        }
        return md.digest().toHex()
    }

    fun sha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).toHex()

    /** Writes [content] to [file] atomically (temp file, fsync, rename). */
    fun writeAtomic(file: File, content: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, ".${file.name}.tmp")
        tmp.outputStream().use { out ->
            out.write(content)
            out.fd.sync()
        }
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: IOException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Total bytes of regular files under [dir], not following symlinks. */
    fun directorySize(dir: File): Long {
        val base = dir.toPath()
        if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS)) return 0
        var total = 0L
        Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) total += attrs.size()
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
        return total
    }

    /**
     * Clears the write bit on every regular file under [dir], so a deployment cannot overwrite its
     * own code by accident. Not a security boundary: directories stay writable, and the workload
     * runs as the owning UID, so it could restore the bit deliberately.
     */
    fun makeReadOnly(dir: File) = setWritableTree(dir, writable = false)

    /** Restores write permission so a tree can be replaced or deleted. */
    fun makeWritable(dir: File) = setWritableTree(dir, writable = true)

    private fun setWritableTree(dir: File, writable: Boolean) {
        val base = dir.toPath()
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (writable) d.toFile().setWritable(true, true)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) file.toFile().setWritable(writable, true)
                return FileVisitResult.CONTINUE
            }
        })
    }

    /**
     * Deletes a tree without following symlinks: links inside it are removed, their targets are
     * untouched. Returns true if [dir] no longer exists.
     */
    fun deleteTree(dir: File): Boolean {
        val base = dir.toPath()
        if (!Files.exists(base, LinkOption.NOFOLLOW_LINKS)) return true
        if (Files.isSymbolicLink(base) || !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(base)
            return true
        }
        makeWritable(dir)
        Files.walkFileTree(base, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file) // for a symlink this deletes the link itself
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(d: Path, exc: IOException?): FileVisitResult {
                Files.deleteIfExists(d)
                return FileVisitResult.CONTINUE
            }
        })
        return !Files.exists(base, LinkOption.NOFOLLOW_LINKS)
    }

    /** Creates (or replaces) a symbolic link at [link] pointing to [target]. */
    fun symlink(target: File, link: File) {
        val linkPath = link.toPath()
        if (Files.exists(linkPath, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(linkPath)) Files.delete(linkPath) else deleteTree(link)
        }
        link.parentFile?.mkdirs()
        Files.createSymbolicLink(linkPath, target.toPath())
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
