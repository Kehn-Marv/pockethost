package dev.pockethost.core.backup

import dev.pockethost.core.crypto.StreamVault
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import kotlin.random.Random

class BackupFormatTest {

    private val pass = "correct horse battery staple".toCharArray()
    private val fast = 100_000 // minimum allowed, keeps tests quick

    private fun backup(files: Map<String, ByteArray>, passphrase: CharArray = pass): ByteArray {
        val out = ByteArrayOutputStream()
        BackupFormat.write(out, passphrase, iterations = fast) { zip ->
            for ((name, data) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun restore(bytes: ByteArray, passphrase: CharArray = pass): Map<String, ByteArray> =
        BackupFormat.read(ByteArrayInputStream(bytes), passphrase) { zip ->
            val out = LinkedHashMap<String, ByteArray>()
            while (true) {
                val e = zip.nextEntry ?: break
                out[e.name] = zip.readBytes()
            }
            out
        }

    @Test
    fun `round trips files including large ones`() {
        val files = mapOf(
            "backup.json" to """{"v":1}""".toByteArray(),
            "projects/a/source/main.py" to "print('hi')".toByteArray(),
            "projects/a/volumes/data/blob.bin" to Random(5).nextBytes(400_000),
        )
        val got = restore(backup(files))
        assertEquals(files.keys, got.keys)
        files.forEach { (k, v) -> assertArrayEquals(k, v, got[k]) }
    }

    @Test
    fun `contents are not readable in the file`() {
        val bytes = backup(mapOf("secret.txt" to "TOP-SECRET-VALUE-123".toByteArray()))
        val text = String(bytes, Charsets.ISO_8859_1)
        assertFalse(text.contains("TOP-SECRET-VALUE-123"))
        assertFalse("file names are encrypted too", text.contains("secret.txt"))
    }

    @Test
    fun `wrong passphrase is rejected`() {
        val bytes = backup(mapOf("a" to byteArrayOf(1)))
        assertThrows(BackupFormat.WrongPassphraseException::class.java) { restore(bytes, "a different passphrase".toCharArray()) }
    }

    @Test
    fun `tampering is detected`() {
        val bytes = backup(mapOf("a" to Random(1).nextBytes(10_000)))
        bytes[bytes.size - 30] = (bytes[bytes.size - 30] + 1).toByte()
        assertThrows(IOException::class.java) { restore(bytes) }
    }

    @Test
    fun `truncation is detected`() {
        val bytes = backup(mapOf("a" to Random(1).nextBytes(200_000)))
        assertThrows(IOException::class.java) { restore(bytes.copyOf(bytes.size - 500)) }
    }

    @Test
    fun `weak passphrases are refused`() {
        assertThrows(IllegalArgumentException::class.java) { backup(mapOf("a" to byteArrayOf()), "short".toCharArray()) }
        assertTrue(BackupFormat.validatePassphrase("aaaaaaaaaaaa".toCharArray()) != null)
    }

    @Test
    fun `streaming vault matches the one shot api and handles exact chunk boundaries`() {
        val key = ByteArray(32) { it.toByte() }
        for (size in intArrayOf(0, 1, 64 * 1024, 2 * 64 * 1024, 2 * 64 * 1024 + 7)) {
            val data = Random(size).nextBytes(size)
            val enc = ByteArrayOutputStream()
            StreamVault.encryptingStream(key, enc).use { it.write(data) }
            val viaOneShot = ByteArrayOutputStream()
            StreamVault.decrypt(key, ByteArrayInputStream(enc.toByteArray()), viaOneShot)
            assertArrayEquals("size=$size", data, viaOneShot.toByteArray())
            val viaStream = StreamVault.decryptingStream(key, ByteArrayInputStream(enc.toByteArray())).readBytes()
            assertArrayEquals("size=$size", data, viaStream)
        }
    }
}
