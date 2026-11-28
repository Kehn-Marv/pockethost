package dev.pockethost.security

import android.content.Context
import dev.pockethost.core.crypto.Aead
import dev.pockethost.core.crypto.AesGcmAead
import dev.pockethost.core.crypto.DekFactory
import java.io.File
import java.security.SecureRandom

/**
 * Owns the device's at-rest key hierarchy and hands out the concrete keys other subsystems need.
 *
 * Hierarchy:
 * ```
 *   Keystore KEK (hardware-backed, non-exportable)
 *     └─ wraps → database DEK (SQLCipher passphrase)
 *     └─ wraps → secrets DEK (authenticated encryption of secret values; plain environment
 *                variables are protected by the database encryption only)
 * ```
 * Each DEK is random, generated once, and persisted only in wrapped form under `files/keys`. The
 * cleartext DEK never touches disk.
 */
class SecurityManager(context: Context) {

    private val appContext = context.applicationContext
    private val keystore = KeystoreKeyManager()
    private val keyDir = File(appContext.filesDir, "keys").apply { mkdirs() }
    private val random = SecureRandom()

    data class Status(
        val hardwareBacked: Boolean,
        val databaseKeyReady: Boolean,
        val secretsKeyReady: Boolean,
    )

    @Volatile
    private var cachedDbKey: ByteArray? = null

    @Volatile
    private var cachedSecretsAead: Aead? = null

    /** The 32-byte SQLCipher passphrase, created and wrapped on first use. */
    @Synchronized
    fun databaseKey(): ByteArray {
        cachedDbKey?.let { return it }
        val key = loadOrCreateDek(File(keyDir, "db.dek"))
        cachedDbKey = key
        return key
    }

    /** Authenticated encryption for secret values (not used for plain environment variables). */
    @Synchronized
    fun secretsAead(): Aead {
        cachedSecretsAead?.let { return it }
        val dek = loadOrCreateDek(File(keyDir, "secrets.dek"))
        val aead = AesGcmAead(dek, random)
        cachedSecretsAead = aead
        return aead
    }

    fun ensureReady(): Status {
        val hw = keystore.ensureReady()
        return Status(
            hardwareBacked = hw,
            databaseKeyReady = databaseKey().isNotEmpty(),
            secretsKeyReady = runCatching { secretsAead() }.isSuccess,
        )
    }

    private fun loadOrCreateDek(file: File): ByteArray {
        if (file.exists()) {
            val wrapped = file.readBytes()
            return keystore.unwrap(wrapped)
        }
        val dek = DekFactory.newDek(random)
        val wrapped = keystore.wrap(dek)
        // Atomic create: write to temp then rename so a crash never leaves a half-written key.
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(wrapped)
        if (!tmp.renameTo(file)) {
            file.writeBytes(wrapped)
            tmp.delete()
        }
        return dek
    }
}
