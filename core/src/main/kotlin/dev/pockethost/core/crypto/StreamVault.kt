package dev.pockethost.core.crypto

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Chunked streaming authenticated encryption for large payloads (backup archives).
 *
 * A single GCM operation is unsuitable for large files (it buffers everything, and the 32-bit block
 * counter caps size). Instead the plaintext is split into fixed-size chunks, each encrypted under
 * the same key with a distinct deterministic nonce (`noncePrefix || chunkCounter`). Every chunk's
 * AAD binds its index and an is-final flag, so:
 *
 * - reordering, dropping, or duplicating a chunk fails authentication, and
 * - truncation is detected because the flagged final chunk never arrives.
 *
 * Format: `"PHV1" | version(1) | flags(1) | noncePrefix(8) | {chunk}*` where each chunk is
 * `len(4) | isFinal(1) | gcm(ciphertext+tag)`. Plaintext is never written to disk by this class.
 */
object StreamVault {
    private const val MAGIC = "PHV1"
    private const val VERSION = 1
    private const val NONCE_PREFIX_LEN = 8
    private const val TAG_BITS = 128
    const val DEFAULT_CHUNK_SIZE = 64 * 1024
    private const val MAX_CHUNK_CIPHERTEXT = 16 * 1024 * 1024 + 16

    class CorruptStreamException(message: String) : IOException(message)

    /** Returns a stream that encrypts everything written to it into [output]. Close it to finish. */
    fun encryptingStream(
        key: ByteArray,
        output: OutputStream,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
        random: SecureRandom = SecureRandom(),
    ): OutputStream = EncryptingStream(key, output, chunkSize, random)

    /** Returns a stream of verified plaintext read from [input]. Fails if the data was altered or cut short. */
    fun decryptingStream(key: ByteArray, input: InputStream): InputStream = DecryptingStream(key, input)

    fun encrypt(key: ByteArray, input: InputStream, output: OutputStream, chunkSize: Int = DEFAULT_CHUNK_SIZE, random: SecureRandom = SecureRandom()) {
        val enc = EncryptingStream(key, output, chunkSize, random, closeUnderlying = false)
        input.copyTo(enc, chunkSize)
        enc.close()
        output.flush()
    }

    fun decrypt(key: ByteArray, input: InputStream, output: OutputStream) {
        DecryptingStream(key, input).copyTo(output)
        output.flush()
    }

    private class EncryptingStream(
        key: ByteArray,
        output: OutputStream,
        private val chunkSize: Int,
        random: SecureRandom,
        private val closeUnderlying: Boolean = true,
    ) : OutputStream() {
        private val keySpec: SecretKeySpec
        private val out = DataOutputStream(output)
        private val noncePrefix = ByteArray(NONCE_PREFIX_LEN).also(random::nextBytes)
        private val buffer: ByteArray
        private var filled = 0
        private var counter = 0L
        private var closed = false

        init {
            require(key.size == 32) { "AES-256 requires a 32-byte key" }
            require(chunkSize in 1..(16 * 1024 * 1024)) { "unreasonable chunk size" }
            keySpec = SecretKeySpec(key, "AES")
            buffer = ByteArray(chunkSize)
            out.writeBytes(MAGIC)
            out.writeByte(VERSION)
            out.writeByte(0)
            out.write(noncePrefix)
        }

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            check(!closed) { "stream closed" }
            var pos = off
            val end = off + len
            while (pos < end) {
                // A full buffer is only emitted once more data arrives, so the true last chunk can
                // always be flagged final on close.
                if (filled == chunkSize) emit(isFinal = false)
                val n = minOf(end - pos, chunkSize - filled)
                System.arraycopy(b, pos, buffer, filled, n)
                filled += n
                pos += n
            }
        }

        override fun flush() = out.flush()

        override fun close() {
            if (closed) return
            closed = true
            emit(isFinal = true)
            out.flush()
            if (closeUnderlying) out.close()
        }

        private fun emit(isFinal: Boolean) {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonceFor(noncePrefix, counter)))
            cipher.updateAAD(aadFor(counter, isFinal))
            val ct = cipher.doFinal(buffer, 0, filled)
            out.writeInt(ct.size)
            out.writeByte(if (isFinal) 1 else 0)
            out.write(ct)
            counter++
            filled = 0
        }
    }

    private class DecryptingStream(key: ByteArray, input: InputStream) : InputStream() {
        private val keySpec: SecretKeySpec
        private val din = DataInputStream(input)
        private val noncePrefix = ByteArray(NONCE_PREFIX_LEN)
        private var current = ByteArray(0)
        private var pos = 0
        private var counter = 0L
        private var finished = false

        init {
            require(key.size == 32) { "AES-256 requires a 32-byte key" }
            keySpec = SecretKeySpec(key, "AES")
            try {
                val magic = ByteArray(4)
                din.readFully(magic)
                if (String(magic, Charsets.US_ASCII) != MAGIC) throw CorruptStreamException("not a PocketHost encrypted stream")
                val version = din.readUnsignedByte()
                if (version != VERSION) throw CorruptStreamException("unsupported version $version")
                din.readUnsignedByte()
                din.readFully(noncePrefix)
            } catch (e: EOFException) {
                throw CorruptStreamException("stream is too short to be valid")
            }
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos == current.size) {
                if (finished) return -1
                nextChunk()
            }
            val n = minOf(len, current.size - pos)
            System.arraycopy(current, pos, b, off, n)
            pos += n
            return n
        }

        private fun nextChunk() {
            val len: Int
            val isFinal: Boolean
            val body: ByteArray
            try {
                len = din.readInt()
                if (len < TAG_BITS / 8 || len > MAX_CHUNK_CIPHERTEXT) throw CorruptStreamException("invalid chunk length")
                isFinal = din.readUnsignedByte() == 1
                body = ByteArray(len)
                din.readFully(body)
            } catch (e: EOFException) {
                throw CorruptStreamException("stream truncated before the final chunk")
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonceFor(noncePrefix, counter)))
            cipher.updateAAD(aadFor(counter, isFinal))
            current = try {
                cipher.doFinal(body)
            } catch (e: Exception) {
                throw CorruptStreamException("chunk $counter failed authentication (wrong key or altered data)")
            }
            pos = 0
            counter++
            if (isFinal) {
                finished = true
                if (din.read() != -1) throw CorruptStreamException("data after the final chunk")
            }
        }
    }

    private fun nonceFor(prefix: ByteArray, counter: Long): ByteArray {
        require(counter in 0..0xFFFF_FFFFL) { "stream too long" }
        val nonce = ByteArray(12)
        System.arraycopy(prefix, 0, nonce, 0, NONCE_PREFIX_LEN)
        nonce[8] = (counter ushr 24 and 0xFF).toByte()
        nonce[9] = (counter ushr 16 and 0xFF).toByte()
        nonce[10] = (counter ushr 8 and 0xFF).toByte()
        nonce[11] = (counter and 0xFF).toByte()
        return nonce
    }

    private fun aadFor(counter: Long, isFinal: Boolean): ByteArray {
        val aad = ByteArray(9)
        for (i in 0 until 8) aad[i] = (counter ushr (8 * (7 - i)) and 0xFF).toByte()
        aad[8] = if (isFinal) 1 else 0
        return aad
    }
}
