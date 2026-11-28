package dev.pockethost.security

import dev.pockethost.core.crypto.Aead
import dev.pockethost.data.Store

/**
 * Per-project secret storage.
 *
 * Values are encrypted with the secrets DEK using AES-256-GCM, and each ciphertext is bound to its
 * `(projectId, name)` through associated data, so a ciphertext copied into another project's row
 * (or renamed) fails authentication instead of silently decrypting. The database is itself
 * encrypted, so secrets are protected by two independent layers.
 *
 * Secret values are only ever decrypted to build a workload's launch environment and its log
 * redactor. They are never logged, never placed in a manifest, and never included in a backup
 * unless the user explicitly opts in with a separate backup passphrase.
 */
class SecretStore(
    private val store: Store,
    private val aead: () -> Aead,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun put(projectId: String, name: String, value: String) {
        require(NAME.matches(name)) { "invalid secret name" }
        val ct = aead().encrypt(value.toByteArray(Charsets.UTF_8), aad(projectId, name))
        store.putSecret(projectId, name, ct, clock())
    }

    fun delete(projectId: String, name: String) = store.deleteSecret(projectId, name)

    /** Names and last-updated times only; values are never returned for display. */
    fun list(projectId: String): List<Pair<String, Long>> = store.secretNames(projectId)

    /** Decrypts all secrets for a project. For the supervisor's launch path only. */
    fun reveal(projectId: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val a = aead()
        for ((name, ct) in store.secretCiphertexts(projectId)) {
            out[name] = a.decrypt(ct, aad(projectId, name)).toString(Charsets.UTF_8)
        }
        return out
    }

    fun revealOne(projectId: String, name: String): String? {
        val ct = store.secretCiphertext(projectId, name) ?: return null
        return aead().decrypt(ct, aad(projectId, name)).toString(Charsets.UTF_8)
    }

    /** True for names that PocketHost reserves for its own use (never injected into a workload). */
    fun isReserved(name: String): Boolean = name.startsWith(RESERVED_PREFIX)

    private fun aad(projectId: String, name: String) = "secret|$projectId|$name".toByteArray(Charsets.UTF_8)

    companion object {
        /** Reserved names hold PocketHost-owned credentials, such as the gateway token. */
        const val RESERVED_PREFIX = "ph."
        const val GATEWAY_TOKEN = "ph.gateway.token"
        const val TELEGRAM_TOKEN = "ph.telegram.token"

        /**
         * Bot id of the one bot migrated from the pre-multi-bot schema. It keeps the legacy secret
         * name [TELEGRAM_TOKEN], so its already-encrypted token (whose AAD is bound to that exact
         * name) keeps decrypting without re-encryption during the migration.
         */
        const val DEFAULT_TELEGRAM_BOT = "default"

        /** The secret name that holds a given bot's token. */
        fun telegramTokenName(botId: String): String =
            if (botId == DEFAULT_TELEGRAM_BOT) TELEGRAM_TOKEN else "$TELEGRAM_TOKEN.$botId"

        // Reserved names may use '.', '_' and '-' so per-bot token names like
        // `ph.telegram.token.my_bot` (bot id = lowercased Telegram username) are valid.
        private val NAME = Regex("^([A-Za-z_][A-Za-z0-9_]*|ph\\.[a-z0-9._-]+)$")
    }
}
