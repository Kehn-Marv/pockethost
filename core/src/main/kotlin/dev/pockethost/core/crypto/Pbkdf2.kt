package dev.pockethost.core.crypto

import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Password-based key derivation (PBKDF2-HMAC-SHA256).
 *
 * Used for user-controlled, portable backup passphrases where no hardware key is involved. The
 * cost is deliberately high; see [DEFAULT_ITERATIONS]. This is distinct from at-rest keys, which
 * are random DEKs wrapped by the Android Keystore rather than derived from a password.
 */
object Pbkdf2 {
    const val DEFAULT_ITERATIONS = 600_000
    const val SALT_LEN = 16

    fun deriveKey(
        passphrase: CharArray,
        salt: ByteArray,
        iterations: Int = DEFAULT_ITERATIONS,
        keyBits: Int = 256,
    ): ByteArray {
        require(salt.size >= SALT_LEN) { "salt must be at least $SALT_LEN bytes" }
        require(iterations >= 100_000) { "iteration count is too low to be safe" }
        val spec = PBEKeySpec(passphrase, salt, iterations, keyBits)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            return factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
