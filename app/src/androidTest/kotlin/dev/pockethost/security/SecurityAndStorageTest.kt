package dev.pockethost.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pockethost.core.crypto.AesGcmAead
import dev.pockethost.data.Exposure
import dev.pockethost.data.PocketDatabase
import dev.pockethost.data.Project
import dev.pockethost.data.SourceKind
import dev.pockethost.data.Store
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.SecureRandom

/**
 * Verifies the at-rest security properties on a real device Keystore and real SQLCipher:
 * key wrapping round-trips, the database file is not readable as plain SQLite, secrets are bound
 * to their slot, and a wrong key cannot open the database.
 */
@RunWith(AndroidJUnit4::class)
class SecurityAndStorageTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun keystore_wraps_and_unwraps() {
        val km = KeystoreKeyManager(alias = "pockethost.test.kek")
        val dek = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val wrapped = km.wrap(dek)
        assertFalse("wrapped must differ from plaintext", wrapped.contentEquals(dek))
        assertArrayEquals(dek, km.unwrap(wrapped))
    }

    @Test
    fun database_file_is_encrypted_on_disk() {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val name = TEST_DB
        context.deleteDatabase(name)
        val helper = PocketDatabase(context, key, name)
        val store = Store(helper)
        store.putSetting("probe", "plaintext-marker-value")
        helper.close()

        val file = context.getDatabasePath(name)
        assertTrue(file.exists())
        val bytes = file.readBytes()
        val header = String(bytes.copyOfRange(0, 16), Charsets.ISO_8859_1)
        assertFalse("database must not have the plain SQLite header", header.startsWith("SQLite format 3"))
        val asText = String(bytes, Charsets.ISO_8859_1)
        assertFalse("stored value must not appear in plaintext", asText.contains("plaintext-marker-value"))
        context.deleteDatabase(name)
    }

    @Test
    fun wrong_key_cannot_open_database() {
        val name = TEST_DB
        context.deleteDatabase(name)
        val good = ByteArray(32).also { SecureRandom().nextBytes(it) }
        PocketDatabase(context, good, name).also { Store(it).putSetting("k", "v"); it.close() }

        val bad = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val helper = PocketDatabase(context, bad, name)
        try {
            Store(helper).setting("k")
            fail("opening with the wrong key must fail")
        } catch (expected: Exception) {
            // SQLCipher reports "file is not a database" for a wrong key.
        } finally {
            helper.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun secrets_round_trip_and_are_slot_bound() {
        val name = TEST_DB
        context.deleteDatabase(name)
        val helper = PocketDatabase(context, ByteArray(32).also { SecureRandom().nextBytes(it) }, name)
        val store = Store(helper)
        val now = System.currentTimeMillis()
        for (id in listOf("p1", "p2")) {
            store.insertProject(
                Project(id, "proj-$id", "python", SourceKind.BLANK, null, null, false, false, Exposure.LOCAL, null, now, now, null),
            )
        }
        val aead = AesGcmAead(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val secrets = SecretStore(store, { aead })

        secrets.put("p1", "API_TOKEN", "s3cr3t-value-123")
        assertEquals("s3cr3t-value-123", secrets.revealOne("p1", "API_TOKEN"))
        assertEquals(listOf("API_TOKEN"), secrets.list("p1").map { it.first })

        // Move p1's ciphertext into p2's slot: decryption must fail because of the AAD binding.
        val stolen = store.secretCiphertext("p1", "API_TOKEN")
        assertNotNull(stolen)
        store.putSecret("p2", "API_TOKEN", stolen!!, now)
        try {
            secrets.revealOne("p2", "API_TOKEN")
            fail("a ciphertext moved to another project must not decrypt")
        } catch (expected: Exception) {
            // AEADBadTagException
        }
        helper.close()
        context.deleteDatabase(name)
    }

    @Test
    fun security_manager_reports_status_and_persists_keys() {
        val sm = SecurityManager(context)
        val status = sm.ensureReady()
        assertTrue(status.databaseKeyReady)
        assertTrue(status.secretsKeyReady)
        val first = sm.databaseKey()
        // A new manager instance (e.g. after process restart) must recover the same key.
        val second = SecurityManager(context).databaseKey()
        assertArrayEquals(first, second)
        val wrappedFile = File(context.filesDir, "keys/db.dek")
        assertTrue(wrappedFile.exists())
        assertFalse("wrapped key file must not contain the raw key", wrappedFile.readBytes().contentEquals(first))
    }

    private companion object {
        /**
         * The tests run inside the app's process, where PocketHost has its own database open. They
         * used to delete and recreate that file, which raced with the app (a run failed with "file
         * is not a database") and wiped the app's projects. They now use a database of their own.
         */
        const val TEST_DB = "security-test.db"
    }
}
