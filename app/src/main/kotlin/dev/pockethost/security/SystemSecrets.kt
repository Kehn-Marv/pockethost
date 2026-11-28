package dev.pockethost.security

import android.util.Base64
import dev.pockethost.core.crypto.Aead
import dev.pockethost.data.Store

/**
 * Device-wide credentials that belong to PocketHost itself rather than to a project (for example
 * the relay device token). Stored encrypted in the settings table and bound to their key name.
 * They are never injected into any workload.
 */
class SystemSecrets(private val store: Store, private val aead: () -> Aead) {

    fun put(name: String, value: String?) {
        if (value == null) {
            store.putSetting(key(name), "")
            return
        }
        val ct = aead().encrypt(value.toByteArray(Charsets.UTF_8), aad(name))
        store.putSetting(key(name), Base64.encodeToString(ct, Base64.NO_WRAP))
    }

    fun get(name: String): String? {
        val raw = store.setting(key(name))?.takeIf { it.isNotEmpty() } ?: return null
        val ct = Base64.decode(raw, Base64.NO_WRAP)
        return aead().decrypt(ct, aad(name)).toString(Charsets.UTF_8)
    }

    fun has(name: String): Boolean = !store.setting(key(name)).isNullOrEmpty()

    private fun key(name: String) = "secret.system.$name"
    private fun aad(name: String) = "system-secret|$name".toByteArray(Charsets.UTF_8)

    companion object {
        const val RELAY_TOKEN = "relay.token"
        const val GIT_TOKEN = "git.token"
    }
}
