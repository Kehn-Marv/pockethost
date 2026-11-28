package dev.pockethost.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.pockethost.core.crypto.KeyWrapper
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Implements the envelope-encryption [KeyWrapper] seam using the Android Keystore.
 *
 * The key-encryption key (KEK) is an AES-256-GCM key generated inside the Keystore. It is
 * non-exportable and, on devices with a secure hardware module, hardware-backed, so even with full
 * read access to app storage an attacker cannot unwrap the data-encryption keys off-device.
 *
 * The KEK is intentionally not bound to user authentication: PocketHost must be able to decrypt
 * while hosting in the background with the screen locked. That trade-off (availability over
 * at-rest-while-locked protection) is documented in the threat model.
 *
 * Wrapped blob layout: `ivLen(1) | iv | ciphertext+tag`.
 */
class KeystoreKeyManager(
    private val alias: String = DEFAULT_ALIAS,
) : KeyWrapper {

    override val keyId: String = alias

    private val keyStore: KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    /** True if the KEK is backed by secure hardware (TEE or StrongBox). */
    var hardwareBacked: Boolean = false
        private set

    private fun getOrCreateKek(): SecretKey {
        (keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let {
            hardwareBacked = detectHardwareBacked(it.secretKey)
            return it.secretKey
        }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        val key = generator.generateKey()
        hardwareBacked = detectHardwareBacked(key)
        return key
    }

    override fun wrap(dek: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKek())
        val iv = cipher.iv
        val ct = cipher.doFinal(dek)
        require(iv.size in 1..255)
        return ByteArray(1 + iv.size + ct.size).also { out ->
            out[0] = iv.size.toByte()
            System.arraycopy(iv, 0, out, 1, iv.size)
            System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
        }
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        require(wrapped.size > 2) { "wrapped key too short" }
        val ivLen = wrapped[0].toInt() and 0xFF
        require(wrapped.size > 1 + ivLen) { "wrapped key malformed" }
        val iv = wrapped.copyOfRange(1, 1 + ivLen)
        val ct = wrapped.copyOfRange(1 + ivLen, wrapped.size)
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKek(), GCMParameterSpec(128, iv))
        return cipher.doFinal(ct)
    }

    /** Ensures the KEK exists and reports whether it is hardware-backed. */
    fun ensureReady(): Boolean {
        getOrCreateKek()
        return hardwareBacked
    }

    private fun detectHardwareBacked(key: SecretKey): Boolean = try {
        val factory = javax.crypto.SecretKeyFactory.getInstance(key.algorithm, ANDROID_KEYSTORE)
        val info = factory.getKeySpec(key, android.security.keystore.KeyInfo::class.java) as android.security.keystore.KeyInfo
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            info.securityLevel != KeyProperties.SECURITY_LEVEL_SOFTWARE
        } else {
            @Suppress("DEPRECATION")
            info.isInsideSecureHardware
        }
    } catch (_: Throwable) {
        false
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        const val DEFAULT_ALIAS = "pockethost.master.kek.v1"
    }
}
