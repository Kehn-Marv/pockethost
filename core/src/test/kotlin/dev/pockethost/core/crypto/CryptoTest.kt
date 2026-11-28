package dev.pockethost.core.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import javax.crypto.AEADBadTagException

class CryptoTest {

    private val key = ByteArray(32) { it.toByte() }

    @Test
    fun `aead round trip`() {
        val aead = AesGcmAead(key)
        val pt = "hello secret".toByteArray()
        val ct = aead.encrypt(pt, aad = "proj_1|TOKEN".toByteArray())
        assertNotEquals(pt.toList(), ct.toList())
        val back = aead.decrypt(ct, aad = "proj_1|TOKEN".toByteArray())
        assertArrayEquals(pt, back)
    }

    @Test
    fun `aead detects wrong aad`() {
        val aead = AesGcmAead(key)
        val ct = aead.encrypt("x".toByteArray(), aad = "proj_1".toByteArray())
        assertThrows(AEADBadTagException::class.java) {
            aead.decrypt(ct, aad = "proj_2".toByteArray())
        }
    }

    @Test
    fun `aead detects tamper`() {
        val aead = AesGcmAead(key)
        val ct = aead.encrypt("payload".toByteArray())
        ct[ct.size - 1] = (ct[ct.size - 1] + 1).toByte()
        assertThrows(AEADBadTagException::class.java) { aead.decrypt(ct) }
    }

    @Test
    fun `aead nonce is unique per call`() {
        val aead = AesGcmAead(key)
        val a = aead.encrypt("same".toByteArray())
        val b = aead.encrypt("same".toByteArray())
        assertNotEquals(a.toList(), b.toList())
    }

    @Test
    fun `stream vault round trips various sizes`() {
        for (size in intArrayOf(0, 1, 1023, 64 * 1024, 64 * 1024 + 1, 200_000)) {
            val data = ByteArray(size).also { SecureRandom().nextBytes(it) }
            val enc = ByteArrayOutputStream()
            StreamVault.encrypt(key, ByteArrayInputStream(data), enc, chunkSize = 64 * 1024)
            val dec = ByteArrayOutputStream()
            StreamVault.decrypt(key, ByteArrayInputStream(enc.toByteArray()), dec)
            assertArrayEquals("size=$size", data, dec.toByteArray())
        }
    }

    @Test
    fun `stream vault detects truncation`() {
        val data = ByteArray(200_000).also { SecureRandom().nextBytes(it) }
        val enc = ByteArrayOutputStream()
        StreamVault.encrypt(key, ByteArrayInputStream(data), enc, chunkSize = 64 * 1024)
        val truncated = enc.toByteArray().copyOf(enc.size() - 100)
        assertThrows(StreamVault.CorruptStreamException::class.java) {
            StreamVault.decrypt(key, ByteArrayInputStream(truncated), ByteArrayOutputStream())
        }
    }

    @Test
    fun `stream vault detects tampered chunk`() {
        val data = ByteArray(1000).also { SecureRandom().nextBytes(it) }
        val enc = ByteArrayOutputStream()
        StreamVault.encrypt(key, ByteArrayInputStream(data), enc)
        val bytes = enc.toByteArray()
        bytes[bytes.size - 20] = (bytes[bytes.size - 20] + 1).toByte()
        assertThrows(StreamVault.CorruptStreamException::class.java) {
            StreamVault.decrypt(key, ByteArrayInputStream(bytes), ByteArrayOutputStream())
        }
    }

    @Test
    fun `passphrase key wrapper round trips and is portable`() {
        val dek = DekFactory.newDek()
        val wrapper = PassphraseKeyWrapper("correct horse battery staple".toCharArray(), iterations = 100_000)
        val wrapped = wrapper.wrap(dek)
        // A fresh wrapper instance (as on another device) with the same passphrase recovers the DEK.
        val other = PassphraseKeyWrapper("correct horse battery staple".toCharArray(), iterations = 100_000)
        assertArrayEquals(dek, other.unwrap(wrapped))
    }

    @Test
    fun `wrong passphrase cannot unwrap`() {
        val dek = DekFactory.newDek()
        val wrapped = PassphraseKeyWrapper("right".toCharArray(), iterations = 100_000).wrap(dek)
        assertThrows(Exception::class.java) {
            PassphraseKeyWrapper("wrong".toCharArray(), iterations = 100_000).unwrap(wrapped)
        }
    }

    @Test
    fun `redactor masks secrets and respects min length`() {
        val r = SecretRedactor(listOf("supersecrettoken", "abc"), minLength = 6)
        val line = "using token supersecrettoken and abc here"
        val out = r.redact(line)
        assertTrue(out.contains("REDACTED"))
        assertTrue("short values are not masked", out.contains("abc"))
        assertTrue(!out.contains("supersecrettoken"))
    }

    @Test
    fun `pbkdf2 is deterministic for same inputs`() {
        val salt = ByteArray(16) { 7 }
        val a = Pbkdf2.deriveKey("pw".toCharArray(), salt, iterations = 100_000)
        val b = Pbkdf2.deriveKey("pw".toCharArray(), salt, iterations = 100_000)
        assertArrayEquals(a, b)
        assertEquals(32, a.size)
    }
}
