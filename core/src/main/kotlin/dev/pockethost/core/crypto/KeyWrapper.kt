package dev.pockethost.core.crypto

import java.security.SecureRandom

/**
 * Envelope-encryption seam.
 *
 * PocketHost never encrypts data directly with a long-lived master key. Instead it generates a
 * random per-purpose data-encryption key (DEK), uses that DEK with [AesGcmAead], and stores the
 * DEK only in wrapped (encrypted) form. A [KeyWrapper] is whatever protects the DEK:
 *
 * - On device: a Keystore-backed implementation whose key-encryption key (KEK) is hardware-bound
 *   and non-exportable (see the Android layer).
 * - For portable backups and host tests: [PassphraseKeyWrapper], which derives the KEK from a user
 *   passphrase with PBKDF2.
 *
 * Keeping this interface in pure `core` lets the DEK lifecycle be designed and tested without
 * Android, and lets the KEK implementation be swapped (hardware, software fallback, passphrase)
 * without touching the data path.
 */
interface KeyWrapper {
    /** Identifies which KEK produced a wrapped blob, so keys can be rotated and versioned. */
    val keyId: String

    fun wrap(dek: ByteArray): ByteArray

    fun unwrap(wrapped: ByteArray): ByteArray
}

/** Generates fresh 256-bit data-encryption keys. */
object DekFactory {
    fun newDek(random: SecureRandom = SecureRandom()): ByteArray =
        ByteArray(32).also(random::nextBytes)
}

/**
 * Software [KeyWrapper] that protects a DEK with a passphrase-derived KEK.
 *
 * The wrapped blob is `salt(16) | aesgcm(dek)` so it is fully self-contained and portable across
 * devices, which is exactly what a hardware-bound wrapper cannot offer. This is the basis of the
 * exportable backup recovery path.
 */
class PassphraseKeyWrapper(
    private val passphrase: CharArray,
    override val keyId: String = "passphrase",
    private val iterations: Int = Pbkdf2.DEFAULT_ITERATIONS,
    private val random: SecureRandom = SecureRandom(),
) : KeyWrapper {

    override fun wrap(dek: ByteArray): ByteArray {
        val salt = ByteArray(Pbkdf2.SALT_LEN).also(random::nextBytes)
        val kek = Pbkdf2.deriveKey(passphrase, salt, iterations)
        val blob = AesGcmAead(kek, random).encrypt(dek, aad = keyId.toByteArray())
        return salt + blob
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        require(wrapped.size > Pbkdf2.SALT_LEN) { "wrapped key too short" }
        val salt = wrapped.copyOfRange(0, Pbkdf2.SALT_LEN)
        val blob = wrapped.copyOfRange(Pbkdf2.SALT_LEN, wrapped.size)
        val kek = Pbkdf2.deriveKey(passphrase, salt, iterations)
        return AesGcmAead(kek, random).decrypt(blob, aad = keyId.toByteArray())
    }
}
