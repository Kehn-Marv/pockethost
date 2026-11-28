package dev.pockethost.core.dataimport

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Directory-tree helpers for data handling. None of them follow symbolic links: a link is always
 * treated as a leaf, so an operation on one tree can never reach into another through a link.
 */
object Trees {

    data class Stats(val files: Int, val bytes: Long)

    fun deleteTree(dir: Path) {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(dir)
            return
        }
        Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult {
                d.toFile().setWritable(true, true)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(d: Path, exc: IOException?): FileVisitResult {
                Files.deleteIfExists(d)
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun isEmptyDirectory(dir: Path): Boolean =
        Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) && (dir.toFile().list()?.isEmpty() ?: true)

    /** Number and total size of regular files under [dir]. */
    fun stats(dir: Path): Stats {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return Stats(0, 0)
        var files = 0
        var bytes = 0L
        Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) {
                    files++
                    bytes += attrs.size()
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
        return Stats(files, bytes)
    }

    /**
     * For a merge: brings every file of [current] that [staged] does not already have into
     * [staged]. Files in [staged] always win; where one tree has a file and the other a folder at
     * the same path, the staged entry wins. Files are hard-linked when the filesystem allows it
     * (no copying, no extra space) and copied otherwise. Returns how many files were brought over.
     */
    fun fillMissing(current: Path, staged: Path, checkpoint: () -> Unit = {}): Int {
        if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) return 0
        var count = 0
        Files.walkFileTree(current, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir == current) return FileVisitResult.CONTINUE
                val target = staged.resolve(current.relativize(dir).toString())
                return when {
                    !Files.exists(target, LinkOption.NOFOLLOW_LINKS) -> {
                        Files.createDirectories(target)
                        FileVisitResult.CONTINUE
                    }
                    Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) -> FileVisitResult.CONTINUE
                    else -> FileVisitResult.SKIP_SUBTREE // staged has a file here: it wins
                }
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                checkpoint()
                val target = staged.resolve(current.relativize(file).toString())
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return FileVisitResult.CONTINUE
                Files.createDirectories(target.parent)
                try {
                    Files.createLink(target, file)
                } catch (e: FileAlreadyExistsException) {
                    return FileVisitResult.CONTINUE
                } catch (e: Exception) {
                    // No hard links here (or not allowed): fall back to a copy.
                    Files.copy(file, target, StandardCopyOption.COPY_ATTRIBUTES)
                }
                count++
                return FileVisitResult.CONTINUE
            }
        })
        return count
    }
}
