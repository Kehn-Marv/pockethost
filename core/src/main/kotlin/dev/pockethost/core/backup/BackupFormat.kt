package dev.pockethost.core.backup

import dev.pockethost.core.crypto.DekFactory
import dev.pockethost.core.crypto.PassphraseKeyWrapper
import dev.pockethost.core.crypto.Pbkdf2
import dev.pockethost.core.crypto.StreamVault
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * The portable, passphrase-protected backup container (`.phbackup`).
 *
 * A device's at-rest keys are bound to its Keystore and cannot leave it, so they are useless for a
 * backup meant to be restored on another phone (or after a factory reset). A backup therefore gets
 * its own random key, and that key is wrapped with a key derived from a passphrase the user chooses
 * (PBKDF2-HMAC-SHA256). Whoever holds the file and the passphrase can restore it; without the
 * passphrase it cannot be opened, and PocketHost cannot recover a forgotten passphrase.
 *
 * Layout: `"PHBK" | version(1) | iterations(4) | wrappedKeyLen(2) | wrappedKey | StreamVault(zip)`.
 */
object BackupFormat {
    private const val MAGIC = "PHBK"
    private const val VERSION = 1
    const val MIN_PASSPHRASE = 10

    class WrongPassphraseException : IOException("Wrong passphrase, or the file is not a PocketHost backup")

    fun validatePassphrase(p: CharArray): String? = when {
        p.size < MIN_PASSPHRASE -> "Use at least $MIN_PASSPHRASE characters"
        p.toSet().size < 4 -> "Use a less repetitive passphrase"
        else -> null
    }

    /** Writes an encrypted backup. [content] receives a ZIP stream to fill. */
    fun write(
        output: OutputStream,
        passphrase: CharArray,
        iterations: Int = Pbkdf2.DEFAULT_ITERATIONS,
        random: SecureRandom = SecureRandom(),
        content: (ZipOutputStream) -> Unit,
    ) {
        validatePassphrase(passphrase)?.let { throw IllegalArgumentException(it) }
        val dek = DekFactory.newDek(random)
        try {
            val wrapped = PassphraseKeyWrapper(passphrase, keyId = "pockethost-backup-v1", iterations = iterations, random = random).wrap(dek)
            val head = DataOutputStream(output)
            head.writeBytes(MAGIC)
            head.writeByte(VERSION)
            head.writeInt(iterations)
            head.writeShort(wrapped.size)
            head.write(wrapped)
            head.flush()
            val encrypted = StreamVault.encryptingStream(dek, NonClosing(output), random = random)
            ZipOutputStream(encrypted).use { zip -> content(zip) }
            output.flush()
        } finally {
            dek.fill(0)
        }
    }

    /** Opens an encrypted backup and hands its verified ZIP stream to [content]. */
    fun <T> read(input: InputStream, passphrase: CharArray, content: (ZipInputStream) -> T): T {
        val din = DataInputStream(input)
        val iterations: Int
        val wrapped: ByteArray
        try {
            val magic = ByteArray(4)
            din.readFully(magic)
            if (String(magic, Charsets.US_ASCII) != MAGIC) throw WrongPassphraseException()
            val version = din.readUnsignedByte()
            if (version != VERSION) throw IOException("Backup format version $version is not supported by this PocketHost")
            iterations = din.readInt()
            if (iterations < 100_000 || iterations > 50_000_000) throw IOException("Backup header is damaged")
            val len = din.readUnsignedShort()
            wrapped = ByteArray(len)
            din.readFully(wrapped)
        } catch (e: EOFException) {
            throw IOException("Backup file is truncated")
        }
        val dek = try {
            PassphraseKeyWrapper(passphrase, keyId = "pockethost-backup-v1", iterations = iterations).unwrap(wrapped)
        } catch (e: Exception) {
            throw WrongPassphraseException()
        }
        try {
            return ZipInputStream(StreamVault.decryptingStream(dek, din)).use { zip -> content(zip) }
        } finally {
            dek.fill(0)
        }
    }

    private class NonClosing(private val out: OutputStream) : OutputStream() {
        override fun write(b: Int) = out.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        override fun flush() = out.flush()
        override fun close() = out.flush()
    }
}
