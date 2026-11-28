package dev.pockethost.data

import android.content.Context
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteOpenHelper

/**
 * The encrypted application database (SQLCipher).
 *
 * The database is keyed with a random 256-bit key supplied in SQLCipher's raw-key form
 * (`x'<hex>'`), which skips SQLCipher's password-based key derivation because the key is already
 * uniformly random. The raw key itself is protected by the Android Keystore (see SecurityManager)
 * and is never written to disk in the clear.
 *
 * Schema changes are applied through numbered migrations in [onUpgrade]; never edit [SCHEMA_V1]
 * once released.
 */
class PocketDatabase(context: Context, rawKey: ByteArray, name: String = DB_NAME) : SQLiteOpenHelper(
    context.applicationContext,
    // Tests pass their own name so they never touch the database the running app has open.
    name,
    toSqlCipherRawKey(rawKey),
    null,
    VERSION,
    1,
    null,
    null,
    true,
) {
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // Spread the (empty) array: rawQuery is a Java varargs method.
        db.rawQuery("PRAGMA foreign_keys = ON", *emptyArray<Any?>()).close()
    }

    override fun onCreate(db: SQLiteDatabase) {
        for (stmt in SCHEMA_V1) db.execSQL(stmt)
        // A fresh database is created at SCHEMA_V1 and then brought up to the current version by the
        // very same migration steps an existing database runs, so new and upgraded installs end up
        // byte-for-byte identical in schema.
        applyMigrations(db, from = 1, to = VERSION)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        applyMigrations(db, from = oldVersion, to = newVersion)
    }

    /** Applies ordered, idempotent migration steps for versions in (from, to]. */
    private fun applyMigrations(db: SQLiteDatabase, from: Int, to: Int) {
        if (from < 2 && to >= 2) for (stmt in MIGRATION_V2) db.execSQL(stmt)
        // Future: if (from < 3 && to >= 3) for (stmt in MIGRATION_V3) db.execSQL(stmt)
    }

    companion object {
        const val DB_NAME = "pockethost.db"
        const val VERSION = 2

        @Volatile
        private var libraryLoaded = false

        fun loadNativeLibrary() {
            if (!libraryLoaded) {
                synchronized(this) {
                    if (!libraryLoaded) {
                        System.loadLibrary("sqlcipher")
                        libraryLoaded = true
                    }
                }
            }
        }

        private fun toSqlCipherRawKey(key: ByteArray): ByteArray {
            require(key.size == 32) { "database key must be 32 bytes" }
            loadNativeLibrary()
            val hex = key.joinToString("") { "%02x".format(it) }
            return "x'$hex'".toByteArray(Charsets.US_ASCII)
        }

        private val SCHEMA_V1 = listOf(
            """
            CREATE TABLE projects (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                runtime TEXT NOT NULL,
                source_kind TEXT NOT NULL,
                source_ref TEXT,
                active_deployment_id TEXT,
                desired_running INTEGER NOT NULL DEFAULT 0,
                auto_start INTEGER NOT NULL DEFAULT 0,
                exposure TEXT NOT NULL DEFAULT 'LOCAL',
                gateway_port INTEGER,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                deleted_at INTEGER
            )
            """,
            "CREATE UNIQUE INDEX idx_projects_name_live ON projects(name) WHERE deleted_at IS NULL",
            """
            CREATE TABLE deployments (
                id TEXT PRIMARY KEY,
                project_id TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                version INTEGER NOT NULL,
                status TEXT NOT NULL,
                manifest_yaml TEXT NOT NULL,
                source_checksum TEXT,
                deps_key TEXT,
                message TEXT,
                created_at INTEGER NOT NULL,
                finished_at INTEGER,
                UNIQUE(project_id, version)
            )
            """,
            """
            CREATE TABLE env_vars (
                project_id TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                name TEXT NOT NULL,
                value TEXT NOT NULL,
                PRIMARY KEY(project_id, name)
            )
            """,
            """
            CREATE TABLE secrets (
                project_id TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                name TEXT NOT NULL,
                ciphertext BLOB NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY(project_id, name)
            )
            """,
            """
            CREATE TABLE workloads (
                project_id TEXT PRIMARY KEY REFERENCES projects(id) ON DELETE CASCADE,
                state TEXT NOT NULL,
                pid INTEGER,
                deployment_id TEXT,
                restart_count INTEGER NOT NULL DEFAULT 0,
                last_exit_code INTEGER,
                last_error TEXT,
                started_at INTEGER,
                updated_at INTEGER NOT NULL,
                epoch TEXT
            )
            """,
            """
            CREATE TABLE jobs (
                id TEXT PRIMARY KEY,
                project_id TEXT NOT NULL,
                type TEXT NOT NULL,
                payload TEXT,
                idempotency_key TEXT UNIQUE,
                idempotent INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL,
                attempt INTEGER NOT NULL DEFAULT 0,
                max_attempts INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                available_at INTEGER NOT NULL,
                lease_expires_at INTEGER,
                started_at INTEGER,
                completed_at INTEGER,
                last_error TEXT,
                last_error_category TEXT
            )
            """,
            "CREATE INDEX idx_jobs_due ON jobs(status, available_at)",
            """
            CREATE TABLE events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                project_id TEXT,
                at INTEGER NOT NULL,
                level TEXT NOT NULL,
                kind TEXT NOT NULL,
                message TEXT NOT NULL
            )
            """,
            "CREATE INDEX idx_events_at ON events(at)",
            """
            CREATE TABLE logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                project_id TEXT NOT NULL,
                deployment_id TEXT,
                at INTEGER NOT NULL,
                level TEXT NOT NULL,
                source TEXT NOT NULL,
                message TEXT NOT NULL
            )
            """,
            "CREATE INDEX idx_logs_project ON logs(project_id, id)",
            """
            CREATE TABLE settings (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """,
            """
            CREATE TABLE telegram (
                project_id TEXT PRIMARY KEY REFERENCES projects(id) ON DELETE CASCADE,
                enabled INTEGER NOT NULL DEFAULT 0,
                delivery_path TEXT NOT NULL DEFAULT '/telegram',
                update_offset INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'DISABLED',
                status_detail TEXT,
                updated_at INTEGER NOT NULL
            )
            """,
            """
            CREATE TABLE telegram_processed (
                project_id TEXT NOT NULL,
                update_id INTEGER NOT NULL,
                at INTEGER NOT NULL,
                PRIMARY KEY(project_id, update_id)
            )
            """,
        ).map { it.trimIndent() }

        /**
         * v2: multi-bot Telegram. The per-project `telegram` row becomes one row per `(project,
         * bot)` in `telegram_bots`, and `telegram_processed` gains `bot_id` in its primary key
         * (each bot has its own update-id sequence). The single existing bot is carried over as
         * bot id 'default', which keeps using the legacy `ph.telegram.token` secret.
         */
        private val MIGRATION_V2 = listOf(
            """
            CREATE TABLE telegram_bots (
                project_id TEXT NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
                bot_id TEXT NOT NULL,
                username TEXT,
                enabled INTEGER NOT NULL DEFAULT 0,
                delivery_path TEXT NOT NULL DEFAULT '/telegram',
                update_offset INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL DEFAULT 'DISABLED',
                status_detail TEXT,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY(project_id, bot_id)
            )
            """,
            """
            INSERT INTO telegram_bots(project_id, bot_id, username, enabled, delivery_path, update_offset, status, status_detail, updated_at)
            SELECT project_id, 'default', NULL, enabled, delivery_path, update_offset, status, status_detail, updated_at FROM telegram
            """,
            "DROP TABLE telegram",
            """
            CREATE TABLE telegram_processed_v2 (
                project_id TEXT NOT NULL,
                bot_id TEXT NOT NULL,
                update_id INTEGER NOT NULL,
                at INTEGER NOT NULL,
                PRIMARY KEY(project_id, bot_id, update_id)
            )
            """,
            """
            INSERT INTO telegram_processed_v2(project_id, bot_id, update_id, at)
            SELECT project_id, 'default', update_id, at FROM telegram_processed
            """,
            "DROP TABLE telegram_processed",
            "ALTER TABLE telegram_processed_v2 RENAME TO telegram_processed",
        ).map { it.trimIndent() }
    }
}
