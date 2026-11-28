package dev.pockethost.core.crypto

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Authenticated encryption with associated data for small values such as secrets and wrapped keys.
 *
 * Implementations prepend a fresh random nonce to the ciphertext. Associated data (AAD) is
 * authenticated but not encrypted; binding a value to its context (project id, secret name) with
 * AAD stops an attacker from moving an encrypted blob to a different slot.
 */
interface Aead {
    /** Returns nonce || ciphertext || tag. */
    fun encrypt(plaintext: ByteArray, aad: ByteArray? = null): ByteArray

    /** Reverses [encrypt]; throws [javax.crypto.AEADBadTagException] on tamper/wrong key/wrong AAD. */
    fun decrypt(blob: ByteArray, aad: ByteArray? = null): ByteArray
}

/**
 * AES-256-GCM via the platform JCA provider (BoringSSL on Android, the JDK provider on host).
 *
 * The 32-byte key is a raw data-encryption key. On device it is produced by unwrapping a
 * Keystore-protected blob; it is never persisted in the clear.
 */
class AesGcmAead(
    key: ByteArray,
    private val random: SecureRandom = SecureRandom(),
) : Aead {
    private val keySpec: SecretKeySpec

    init {
        require(key.size == 32) { "AES-256 requires a 32-byte key, got ${key.size}" }
        keySpec = SecretKeySpec(key, "AES")
    }

    override fun encrypt(plaintext: ByteArray, aad: ByteArray?): ByteArray {
        val nonce = ByteArray(NONCE_LEN).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        aad?.let(cipher::updateAAD)
        val ct = cipher.doFinal(plaintext)
        return nonce + ct
    }

    override fun decrypt(blob: ByteArray, aad: ByteArray?): ByteArray {
        require(blob.size >= NONCE_LEN + TAG_BITS / 8) { "ciphertext too short" }
        val nonce = blob.copyOfRange(0, NONCE_LEN)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce))
        aad?.let(cipher::updateAAD)
        return cipher.doFinal(blob, NONCE_LEN, blob.size - NONCE_LEN)
    }

    companion object {
        const val NONCE_LEN = 12
        const val TAG_BITS = 128
        private const val TRANSFORM = "AES/GCM/NoPadding"
    }
}
