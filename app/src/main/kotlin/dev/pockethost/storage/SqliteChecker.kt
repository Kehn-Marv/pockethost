package dev.pockethost.storage

import dev.pockethost.core.runtime.ExecutionBackend
import dev.pockethost.runtime.PythonRuntimeProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Runs `PRAGMA integrity_check` on imported SQLite files with the embedded Python, so the check uses
 * the same SQLite library the workload will use (a database that needs a newer SQLite than the
 * phone has fails here instead of in the app).
 *
 * It runs as a separate process: a damaged or hostile database file can at worst crash that
 * process, not PocketHost. The databases are opened read-write in the staging directory, so SQLite
 * applies a `-wal` file that came with a database, as the app would on first open.
 */
class SqliteChecker(private val python: PythonRuntimeProvider, private val backend: ExecutionBackend) {

    /** [ok] is null when the check could not finish (for example it timed out). */
    data class Result(val relative: String, val ok: Boolean?, val detail: String)

    @Serializable
    private data class Line(val path: String? = null, val ok: Boolean? = null, val messages: List<String> = emptyList(), val error: String? = null, val sqlite: String? = null)

    private val json = Json { ignoreUnknownKeys = true }

    var lastSqliteVersion: String? = null
        private set

    suspend fun check(baseDir: File, files: List<File>, timeoutMillis: Long = 10 * 60_000L): List<Result> = withContext(Dispatchers.IO) {
        if (files.isEmpty()) return@withContext emptyList()
        // The imported files must never be importable as Python modules (an archive could contain
        // json.py), and the run must not leave HOME or TMPDIR folders in the import. So Python runs
        // in an empty scratch folder beside the import, with -P so that folder is not on sys.path
        // either, and the databases are passed by absolute path.
        val scratch = File(baseDir.absoluteFile.parentFile ?: baseDir, "check-" + java.util.UUID.randomUUID())
        val lines = mutableListOf<String>()
        val code = try {
            val spec = python.adHocSpec(listOf("-P", "-c", SCRIPT) + files.map { it.absolutePath }, scratch)
            val handle = backend.launch(spec)
            val reader = CoroutineScope(Dispatchers.IO).launch { handle.output.collect { lines += it.text } }
            val exit = withTimeoutOrNull(timeoutMillis) { handle.awaitExit() }
            if (exit == null) handle.terminate(5_000)
            withTimeoutOrNull(3_000) { reader.join() }
            reader.cancel()
            exit
        } finally {
            dev.pockethost.project.FileOps.deleteTree(scratch)
        }

        val byPath = HashMap<String, Line>()
        for (raw in lines) {
            val l = runCatching { json.decodeFromString(Line.serializer(), raw.trim()) }.getOrNull() ?: continue
            if (l.sqlite != null) lastSqliteVersion = l.sqlite
            l.path?.let { byPath[it] = l }
        }
        files.map { f ->
            val rel = f.relativeTo(baseDir).invariantSeparatorsPath
            val l = byPath[f.absolutePath]
            when {
                l == null && code == null -> Result(rel, null, "The check did not finish within ${timeoutMillis / 60_000} minutes")
                l == null -> Result(rel, null, "The check did not report a result (exit code $code)")
                l.error != null -> Result(rel, false, l.error)
                l.ok == true -> Result(rel, true, "integrity check passed")
                else -> Result(rel, false, l.messages.take(3).joinToString("; ").ifEmpty { "integrity check failed" })
            }
        }
    }

    companion object {
        private val SCRIPT = """
            import json, sqlite3, sys
            print(json.dumps({"sqlite": sqlite3.sqlite_version}), flush=True)
            for p in sys.argv[1:]:
                r = {"path": p}
                try:
                    con = sqlite3.connect(p, timeout=5)
                    try:
                        rows = [row[0] for row in con.execute("PRAGMA integrity_check(20)")]
                        r["ok"] = rows == ["ok"]
                        r["messages"] = [str(x) for x in rows[:20]]
                    finally:
                        con.close()
                except Exception as e:
                    r["ok"] = False
                    r["error"] = type(e).__name__ + ": " + str(e)
                print(json.dumps(r), flush=True)
        """.trimIndent()
    }
}
