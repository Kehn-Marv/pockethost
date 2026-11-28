package dev.pockethost.core.dataimport

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Finds SQLite databases in imported data and notices signs that they were copied while open.
 *
 * A database is recognised by its 16-byte header, not its name. A non-empty `-wal` or `-journal`
 * file beside it means a connection was open (or did not close cleanly) when it was copied; the data
 * may be out of date or inconsistent unless both files were copied at the same instant. `-shm` files
 * are scratch memory for one machine and are removed: SQLite recreates them.
 */
object SqliteFiles {

    private val MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    private val SIDECARS = listOf("-wal", "-journal", "-shm")

    data class Database(val path: Path, val relative: String, val bytes: Long, val walPresent: Boolean, val journalPresent: Boolean)

    data class Scan(val databases: List<Database>, val removedShm: List<String>)

    fun isSqlite(file: Path): Boolean = try {
        Files.newInputStream(file).use { input ->
            val head = ByteArray(MAGIC.size)
            var off = 0
            while (off < head.size) {
                val n = input.read(head, off, head.size - off)
                if (n == -1) return false
                off += n
            }
            head.contentEquals(MAGIC)
        }
    } catch (_: IOException) {
        false
    }

    /** Scans [dir] and, if [removeShm], deletes `-shm` files that belong to a database. */
    fun scan(dir: Path, removeShm: Boolean = true, maxDatabases: Int = 100): Scan {
        val dbs = mutableListOf<Database>()
        val shm = mutableListOf<Path>()
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return Scan(emptyList(), emptyList())
        Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                val name = file.fileName.toString()
                when {
                    name.endsWith("-shm") -> shm.add(file) // .add not += : see DirectorySwap note (K2 platform-type +=)
                    SIDECARS.any { name.endsWith(it) } -> Unit
                    dbs.size < maxDatabases && attrs.size() >= MAGIC.size && isSqlite(file) -> {
                        fun nonEmpty(suffix: String): Boolean {
                            val p = file.resolveSibling(name + suffix)
                            return Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && Files.size(p) > 0
                        }
                        dbs += Database(file, dir.relativize(file).toString().replace('\\', '/'), attrs.size(), nonEmpty("-wal"), nonEmpty("-journal"))
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
        val removed = mutableListOf<String>()
        if (removeShm) {
            for (f in shm) {
                val base = f.resolveSibling(f.fileName.toString().removeSuffix("-shm"))
                if (Files.isRegularFile(base, LinkOption.NOFOLLOW_LINKS) && isSqlite(base)) {
                    Files.deleteIfExists(f)
                    removed += dir.relativize(f).toString().replace('\\', '/')
                }
            }
        }
        return Scan(dbs.sortedBy { it.relative }, removed)
    }
}
