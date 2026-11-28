package dev.pockethost.core.dataimport

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

class SqliteFilesTest {

    private lateinit var dir: Path
    private val header = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("ph-sqlite")
    }

    @After
    fun tearDown() = Trees.deleteTree(dir)

    @Test
    fun `databases are found by header, sidecars are noticed and shm files removed`() {
        Files.write(dir.resolve("app.db"), header + ByteArray(4096))
        Files.write(dir.resolve("app.db-wal"), ByteArray(100))
        Files.write(dir.resolve("app.db-shm"), ByteArray(100))
        Files.createDirectories(dir.resolve("sub"))
        Files.write(dir.resolve("sub/cache.sqlite3"), header + ByteArray(10))
        Files.write(dir.resolve("sub/cache.sqlite3-journal"), ByteArray(0)) // empty: not a hot journal
        Files.write(dir.resolve("notes.db"), "not sqlite".toByteArray())
        Files.write(dir.resolve("other-shm"), ByteArray(5)) // no database beside it: left alone

        val scan = SqliteFiles.scan(dir)
        assertEquals(listOf("app.db", "sub/cache.sqlite3"), scan.databases.map { it.relative })
        val app = scan.databases.first()
        assertTrue(app.walPresent)
        assertFalse(app.journalPresent)
        assertFalse(scan.databases[1].journalPresent)
        assertEquals(listOf("app.db-shm"), scan.removedShm)
        assertFalse(Files.exists(dir.resolve("app.db-shm")))
        assertTrue(Files.exists(dir.resolve("other-shm")))
    }
}
