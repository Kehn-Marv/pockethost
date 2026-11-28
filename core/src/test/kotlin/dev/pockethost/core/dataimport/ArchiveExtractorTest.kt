package dev.pockethost.core.dataimport

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Tar fixtures in src/test/resources/dataimport were written by Python's tarfile module (GNU, pax
 * and ustar formats), so the reader is checked against an independent implementation.
 */
class ArchiveExtractorTest {

    private lateinit var root: Path
    private lateinit var staging: Path

    @Before
    fun setUp() {
        root = Files.createTempDirectory("ph-extract")
        staging = Files.createDirectory(root.resolve("staging"))
    }

    @After
    fun tearDown() = Trees.deleteTree(root)

    private fun fixture(name: String): ByteArray =
        javaClass.getResourceAsStream("/dataimport/$name")!!.use { it.readBytes() }

    private fun extract(bytes: ByteArray, options: ArchiveExtractor.Options = ArchiveExtractor.Options(maxBytes = 10_000_000)): ArchiveExtractor.Report {
        val (kind, stream) = ArchiveExtractor.open(ByteArrayInputStream(bytes))
        return ArchiveExtractor.extract(kind, stream, staging, options)
    }

    private fun zip(vararg entries: Pair<String, String?>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, content) in entries) {
                z.putNextEntry(ZipEntry(name))
                content?.let { z.write(it.toByteArray()) }
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun read(rel: String) = String(Files.readAllBytes(staging.resolve(rel)))

    @Test
    fun `gnu tar from python extracts files and skips links and pipes`() {
        val r = extract(fixture("gnu.tar.gz"))
        assertEquals(ArchiveExtractor.Kind.TAR_GZ, r.kind)
        assertEquals("hello\n", read("app.txt"))
        assertEquals(1000, Files.size(staging.resolve("nested/deep/file.bin")))
        val bin = Files.readAllBytes(staging.resolve("nested/deep/file.bin"))
        assertTrue(bin.withIndex().all { (i, b) -> b == (i % 251).toByte() })
        assertEquals("long name\n", read("d".repeat(60) + "/" + "f".repeat(120) + ".txt"))
        assertTrue(Files.isDirectory(staging.resolve("emptydir")))
        assertEquals(setOf("link" to "symbolic link", "hard" to "hard link", "pipe" to "device or pipe"), r.skipped.map { it.path to it.reason }.toSet())
        assertFalse("links are never created", Files.exists(staging.resolve("link")))
        assertEquals(3, r.files)
    }

    @Test
    fun `pax tar keeps long and non-ascii names and modification times`() {
        extract(fixture("pax.tar.gz"))
        assertEquals("\u00e9t\u00e9\n", read("donn\u00e9es/\u00e9t\u00e9.txt"))
        assertEquals("pax long\n", read("p".repeat(90) + "/" + "q".repeat(110) + ".txt"))
        assertEquals(1_600_000_000_000L, Files.getLastModifiedTime(staging.resolve("plain.txt")).toMillis())
    }

    @Test
    fun `plain ustar uses the prefix field for long paths`() {
        val r = extract(fixture("ustar.tar"))
        assertEquals(ArchiveExtractor.Kind.TAR, r.kind)
        assertEquals("split\n", read("u".repeat(80) + "/" + "v".repeat(60) + ".txt"))
        assertEquals("A\n", read("a.txt"))
    }

    @Test
    fun `entries escaping the folder reject the whole archive`() {
        assertTrue(assertThrows(ImportProblem::class.java) { extract(fixture("evil.tar.gz")) }.message!!.contains(".."))
        assertTrue(assertThrows(ImportProblem::class.java) { extract(fixture("absolute.tar.gz")) }.message!!.contains("absolute"))
        for (name in listOf("../x.txt", "a/../../x.txt", "/etc/x", "C:/x", "a\\..\\..\\x")) {
            Trees.deleteTree(staging); Files.createDirectory(staging)
            assertThrows(name, ImportProblem::class.java) { extract(zip(name to "x")) }
        }
        assertFalse(Files.exists(root.resolve("x.txt")))
    }

    @Test
    fun `truncated archives are reported`() {
        val e = assertThrows(ImportProblem::class.java) { extract(fixture("truncated.tar.gz")) }
        assertTrue(e.message, e.message!!.contains("truncated"))
    }

    @Test
    fun `zip extracts nested files, normalises dot segments and drops mac metadata`() {
        val r = extract(zip("./app.db" to "db", "uploads/" to null, "uploads/a.txt" to "a", "__MACOSX/._app.db" to "junk", "uploads/.DS_Store" to "junk"))
        assertEquals(ArchiveExtractor.Kind.ZIP, r.kind)
        assertEquals("db", read("app.db"))
        assertEquals("a", read("uploads/a.txt"))
        assertFalse(Files.exists(staging.resolve("__MACOSX")))
        assertFalse(Files.exists(staging.resolve("uploads/.DS_Store")))
        assertEquals(listOf("app.db", "uploads/"), r.topLevel)
        assertEquals(2, r.files)
    }

    @Test
    fun `a lone folder named like the volume is unwrapped, any other folder is kept`() {
        val wrapped = extract(zip("data/app.db" to "db", "data/uploads/a.txt" to "a"), ArchiveExtractor.Options(maxBytes = 1_000_000, unwrapNames = setOf("data")))
        assertEquals("data", wrapped.unwrapped)
        assertEquals("db", read("app.db"))

        Trees.deleteTree(staging); Files.createDirectory(staging)
        val kept = extract(zip("uploads/a.txt" to "a"), ArchiveExtractor.Options(maxBytes = 1_000_000, unwrapNames = setOf("data")))
        assertNull(kept.unwrapped)
        assertEquals("a", read("uploads/a.txt"))
    }

    @Test
    fun `size and entry limits stop extraction`() {
        val big = zip("big.bin" to "x".repeat(5_000))
        val e = assertThrows(ImportProblem::class.java) { extract(big, ArchiveExtractor.Options(maxBytes = 1_000)) }
        assertTrue(e.message!!.contains("larger than"))
        Trees.deleteTree(staging); Files.createDirectory(staging)
        val many = zip(*(1..20).map { "f$it.txt" to "x" }.toTypedArray())
        assertThrows(ImportProblem::class.java) { extract(many, ArchiveExtractor.Options(maxBytes = 1_000_000, maxEntries = 10)) }
    }

    @Test
    fun `a file and a folder with the same path conflict`() {
        assertThrows(ImportProblem::class.java) { extract(zip("a" to "file", "a/b.txt" to "x")) }
    }

    @Test
    fun `anything that is not an archive is stored as one file under a safe name`() {
        val sqlite = "SQLite format 3\u0000".toByteArray() + ByteArray(100)
        val r = extract(sqlite, ArchiveExtractor.Options(maxBytes = 1_000_000, singleFileName = "../../app.db"))
        assertEquals(ArchiveExtractor.Kind.SINGLE_FILE, r.kind)
        assertEquals(listOf("app.db"), r.topLevel)
        assertEquals(116, Files.size(staging.resolve("app.db")))
        assertEquals("imported-file", ArchiveExtractor.sanitizeFileName(".."))
        assertEquals("notes.txt", ArchiveExtractor.sanitizeFileName("C:\\Users\\me\\notes.txt"))
    }

    @Test
    fun `a gzip file that is not a tar archive is kept compressed`() {
        val out = ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(out).use { it.write("just text".toByteArray()) }
        val r = extract(out.toByteArray(), ArchiveExtractor.Options(maxBytes = 1_000_000, singleFileName = "dump.sql.gz"))
        assertEquals(ArchiveExtractor.Kind.SINGLE_FILE, r.kind)
        assertTrue(Files.readAllBytes(staging.resolve("dump.sql.gz")).contentEquals(out.toByteArray()))
    }
}
