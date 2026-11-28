package dev.pockethost

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.pockethost.core.dataimport.DirectorySwap
import dev.pockethost.core.dataimport.EnvFile
import dev.pockethost.core.dataimport.ImportProblem
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.manifest.ResourceProfile
import dev.pockethost.deploy.DeploymentManager
import dev.pockethost.project.ProjectManager
import dev.pockethost.storage.DataImporter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Bringing existing data in and out, on a real device: staging, SQLite checks with the embedded
 * Python, snapshot-protected switching with a running workload, undo, merge, archives produced by
 * Python's own tarfile, downloads, routing of data folders at project import, `.env` import,
 * export, `migrate:` on deploy, and repair of an interrupted switch.
 */
@RunWith(AndroidJUnit4::class)
class DataImportDeviceTest {

    private val graph: AppGraph = PocketHostApp.instance.graph
    private val created = mutableListOf<String>()
    private val profile = ResourceProfile.PERFORMANCE
    private val work = File(PocketHostApp.instance.cacheDir, "data-import-test").apply { mkdirs() }

    @After
    fun cleanup() {
        runBlocking {
            for (id in created) {
                runCatching { graph.supervisor.stop(id) }
                runCatching { graph.projects.trash(id) }
                runCatching { graph.projects.purge(id) }
            }
        }
        work.deleteRecursively()
    }

    private fun create(template: String, prefix: String): String {
        val r = graph.projects.createFromTemplate(template, "$prefix-${System.nanoTime().toString(36).takeLast(6)}")
        assertTrue("create failed: $r", r is ProjectManager.CreateResult.Created)
        return (r as ProjectManager.CreateResult.Created).project.id.also { created += it }
    }

    private suspend fun deploy(id: String) {
        val built = graph.deployments.build(id) as DeploymentManager.BuildResult.Ready
        graph.deployments.activate(id, built.deployment.id)
    }

    private suspend fun awaitState(id: String, vararg states: WorkloadState, timeoutMs: Long = 45_000): WorkloadState =
        withTimeout(timeoutMs) { graph.supervisor.snapshots.first { it[id]?.state in states }[id]!!.state }

    private fun volume(id: String, name: String = "data") = graph.paths.volume(id, name).apply { mkdirs() }

    private fun zipOf(name: String, vararg entries: Pair<String, ByteArray>): File {
        val f = File(work, name)
        ZipOutputStream(f.outputStream()).use { z ->
            for ((path, bytes) in entries) {
                z.putNextEntry(ZipEntry(path))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return f
    }

    /** A real SQLite database with [rows] rows in table t, written by Android's own SQLite. */
    private fun sqliteBytes(rows: Int): ByteArray {
        val f = File(work, "db-${System.nanoTime()}.db")
        SQLiteDatabase.openOrCreateDatabase(f, null).use { db ->
            db.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
            repeat(rows) { db.execSQL("INSERT INTO t(v) VALUES (?)", arrayOf<Any>("row $it")) }
        }
        return f.readBytes().also { f.delete() }
    }

    private fun countRows(db: File): Int =
        SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READONLY).use { d ->
            d.rawQuery("SELECT count(*) FROM t", null).use { c -> c.moveToFirst(); c.getInt(0) }
        }

    private suspend fun python(vararg args: String): Int {
        val handle = graph.backend.launch(graph.python.adHocSpec(args.toList(), work))
        return handle.awaitExit()
    }

    @Test
    fun replace_checks_sqlite_switches_a_running_app_and_undo_restores() = runBlocking {
        val id = create("http-api", "imp")
        deploy(id)
        graph.supervisor.start(id, profile)
        awaitState(id, WorkloadState.RUNNING)
        File(volume(id), "marker.txt").writeText("before")

        val zip = zipOf("data.zip", "app.db" to sqliteBytes(25), "uploads/a.txt" to "a".toByteArray())
        val staged = graph.dataImports.stageAndWait(id, "data", DataImporter.Source.LocalFile(zip))
        assertEquals(listOf<String>(), staged.errors)
        assertEquals(2, staged.files)
        assertEquals("app.db: integrity check passed", staged.databases.single().let { "${it.relative}: ${it.detail}" })
        assertTrue("the live volume is untouched while staged", File(volume(id), "marker.txt").exists())

        val message = graph.dataImports.commitAndWait(id, DataImporter.Mode.REPLACE)
        assertTrue(message, message.contains("running again"))
        val vol = volume(id)
        assertFalse("replace removes files that were not imported", File(vol, "marker.txt").exists())
        assertEquals(25, countRows(File(vol, "app.db")))
        assertEquals("a", File(vol, "uploads/a.txt").readText())
        assertEquals(WorkloadState.RUNNING, graph.supervisor.snapshot(id)!!.state)
        val record = graph.dataRecords.lastImport(id)
        assertNotNull(record)
        assertNotNull("the pre-import snapshot exists", graph.snapshots.get(id, record!!.snapshotId))

        assertNull(graph.dataImports.undoImport(id))
        graph.dataImports.awaitIdle(id)
        assertEquals("before", File(vol, "marker.txt").readText())
        assertFalse(File(vol, "app.db").exists())
        assertNull("undo clears the record", graph.dataRecords.lastImport(id))
        awaitState(id, WorkloadState.RUNNING)
        Unit
    }

    @Test
    fun merge_keeps_other_files_and_overwrites_matching_ones() = runBlocking {
        val id = create("worker", "merge")
        File(volume(id), "keep.txt").writeText("kept")
        File(volume(id), "shared.txt").writeText("old")
        graph.dataImports.stageAndWait(id, "data", DataImporter.Source.LocalFile(zipOf("m.zip", "shared.txt" to "new".toByteArray(), "added.txt" to "added".toByteArray())))
        val message = graph.dataImports.commitAndWait(id, DataImporter.Mode.MERGE)
        assertTrue(message, message.contains("merged"))
        assertEquals("kept", File(volume(id), "keep.txt").readText())
        assertEquals("new", File(volume(id), "shared.txt").readText())
        assertEquals("added", File(volume(id), "added.txt").readText())
    }

    @Test
    fun a_damaged_database_blocks_the_import_and_leaves_data_untouched() = runBlocking {
        val id = create("worker", "bad")
        File(volume(id), "keep.txt").writeText("kept")
        val damaged = "SQLite format 3\u0000".toByteArray() + ByteArray(4000) { (it * 31).toByte() }
        val staged = graph.dataImports.stageAndWait(id, "data", DataImporter.Source.LocalFile(zipOf("bad.zip", "app.db" to damaged)))
        assertTrue("errors: ${staged.errors}", staged.errors.single().startsWith("app.db is damaged"))
        assertEquals("This import has problems that must be fixed first", graph.dataImports.commit(id, DataImporter.Mode.REPLACE))
        graph.dataImports.cancel(id)
        assertEquals("kept", File(volume(id), "keep.txt").readText())
        assertFalse(File(volume(id), "app.db").exists())
        assertEquals("staging is cleaned up", 0, File(graph.paths.root(id), DirectorySwap.WORK_DIR).list()?.size ?: 0)
    }

    @Test
    fun imported_files_are_never_run_and_the_check_leaves_nothing_in_the_import() = runBlocking {
        val id = create("worker", "safe")
        val ran = File(work, "ran.txt")
        // Named like the modules the checker imports: if the import were on sys.path, these would run.
        val payload = "open('${ran.absolutePath}', 'w').write('ran')\n".toByteArray()
        val zip = zipOf("modules.zip", "app.db" to sqliteBytes(3), "json.py" to payload, "sqlite3.py" to payload)
        val staged = graph.dataImports.stageAndWait(id, "data", DataImporter.Source.LocalFile(zip))
        assertFalse("a file from the import was executed", ran.exists())
        assertEquals("app.db: integrity check passed", staged.databases.single().let { "${it.relative}: ${it.detail}" })
        assertEquals(setOf("app.db", "json.py", "sqlite3.py"), staged.dir.list()!!.toSet())
        graph.dataImports.commitAndWait(id, DataImporter.Mode.REPLACE)
        assertEquals(setOf("app.db", "json.py", "sqlite3.py"), volume(id).list()!!.toSet())
        assertEquals("no scratch folders are left beside the import", 0, File(graph.paths.root(id), DirectorySwap.WORK_DIR).list()?.size ?: 0)
    }

    @Test
    fun a_database_copied_while_open_is_flagged_and_its_wal_is_applied() = runBlocking {
        val id = create("worker", "wal")
        val live = File(work, "live.db")
        val db = SQLiteDatabase.openOrCreateDatabase(live, null)
        val copies: List<Pair<String, ByteArray>>
        try {
            db.enableWriteAheadLogging()
            db.execSQL("CREATE TABLE t(id INTEGER PRIMARY KEY, v TEXT)")
            repeat(40) { db.execSQL("INSERT INTO t(v) VALUES ('x')") }
            // Copy while the connection is open: committed rows are still in the -wal file.
            copies = listOf("", "-wal", "-shm").mapNotNull { suffix -> File(live.path + suffix).takeIf { it.exists() }?.let { "app.db$suffix" to it.readBytes() } }
        } finally {
            db.close()
        }
        assertTrue("the test needs a -wal file: ${copies.map { it.first }}", copies.any { it.first == "app.db-wal" })
        val staged = graph.dataImports.stageAndWait(id, "data", DataImporter.Source.LocalFile(zipOf("wal.zip", *copies.toTypedArray())))
        assertTrue("warnings: ${staged.warnings}", staged.warnings.any { it.contains("app.db came with its -wal file") })
        assertEquals(listOf<String>(), staged.errors)
        graph.dataImports.commitAndWait(id, DataImporter.Mode.REPLACE)
        // Checked before opening the database here: SQLite itself creates -wal and -shm files on open.
        assertFalse("-shm files are never imported", File(volume(id), "app.db-shm").exists())
        assertFalse("the check applied the -wal file to the database", File(volume(id), "app.db-wal").exists())
        assertEquals("rows from the -wal file are present", 40, countRows(File(volume(id), "app.db")))
    }

    @Test
    fun tar_gz_from_pythons_tarfile_imports_and_links_are_skipped_or_rejected() = runBlocking {
        val id = create("worker", "tar")
        val good = File(work, "good.tar.gz")
        val script = """
            import io, sys, tarfile
            with tarfile.open(sys.argv[1], "w:gz") as t:
                data = b"from python\n"
                ti = tarfile.TarInfo("notes/readme.txt"); ti.size = len(data); t.addfile(ti, io.BytesIO(data))
                li = tarfile.TarInfo("notes/link"); li.type = tarfile.SYMTYPE; li.linkname = "/etc/hosts"; t.addfile(li)
                if len(sys.argv) > 2:
                    ev = tarfile.TarInfo("../evil.txt"); ev.size = 4; t.addfile(ev, io.BytesIO(b"evil"))
        """.trimIndent()
        assertEquals(0, python("-c", script, good.path))
        val staged = graph.dataImports.stageAndWait(id, "data", DataImporter.Source.LocalFile(good))
        assertEquals("tar.gz archive", staged.kind)
        assertTrue(staged.warnings.toString(), staged.warnings.any { it.startsWith("Skipped 1 link") })
        graph.dataImports.commitAndWait(id, DataImporter.Mode.REPLACE)
        assertEquals("from python\n", File(volume(id), "notes/readme.txt").readText())
        assertFalse("links are never created", File(volume(id), "notes/link").exists())

        val evil = File(work, "evil.tar.gz")
        assertEquals(0, python("-c", script, evil.path, "evil"))
        val e = runCatching { graph.dataImports.stageAndWait(id, "data", DataImporter.Source.LocalFile(evil)) }.exceptionOrNull()
        assertTrue("expected a refusal, got $e", e is ImportProblem && e.message!!.contains(".."))
        assertFalse(File(graph.paths.root(id), "evil.txt").exists())
        assertEquals("from python\n", File(volume(id), "notes/readme.txt").readText())
    }

    @Test
    fun url_download_is_checked_against_its_sha256() = runBlocking {
        val id = create("worker", "url")
        val zip = zipOf("served.zip", "hello.txt" to "over http".toByteArray())
        val bytes = zip.readBytes()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val serving = Thread {
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    s.use {
                        val reader = it.getInputStream().bufferedReader()
                        while (reader.readLine()?.isNotEmpty() == true) Unit
                        it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        it.getOutputStream().write(bytes)
                        it.getOutputStream().flush()
                    }
                }
            }.apply { isDaemon = true; start() }
            val url = "http://127.0.0.1:${server.localPort}/served.zip"
            val wrong = "0".repeat(64)
            val e = runCatching { graph.dataImports.stageAndWait(id, "data", DataImporter.Source.Url(url, wrong)) }.exceptionOrNull()
            assertTrue("a wrong checksum must be refused, got $e", e?.message?.contains("checksum") == true)
            val staged = graph.dataImports.stageAndWait(id, "data", DataImporter.Source.Url(url, sha))
            assertEquals(1, staged.files)
            graph.dataImports.commitAndWait(id, DataImporter.Mode.REPLACE)
            assertEquals("over http", File(volume(id), "hello.txt").readText())
            serving.interrupt()
        }
    }

    @Test
    fun url_import_does_not_follow_a_redirect_away_from_the_device() = runBlocking {
        val id = create("worker", "redir")
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            Thread {
                runCatching {
                    server.accept().use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        while (reader.readLine()?.isNotEmpty() == true) Unit
                        s.getOutputStream().write("HTTP/1.1 302 Found\r\nLocation: http://example.com/data.zip\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                }
            }.apply { isDaemon = true; start() }
            val e = runCatching {
                graph.dataImports.stageAndWait(id, "data", DataImporter.Source.Url("http://127.0.0.1:${server.localPort}/data.zip", null))
            }.exceptionOrNull()
            assertTrue("expected a refused redirect, got $e", e?.message?.contains("redirect (HTTP 302) to http://example.com was not followed") == true)
        }
        assertEquals(0, volume(id).list()!!.size)
    }

    @Test
    fun a_project_zip_with_a_data_folder_puts_it_in_the_volume() = runBlocking {
        val name = "route-${System.nanoTime().toString(36).takeLast(6)}"
        val zip = zipOf(
            "project.zip",
            "pockethost.yaml" to "name: $name\nruntime: python\nentrypoint: main.py\nvolumes:\n  - name: data\n    path: data\n".toByteArray(),
            "main.py" to "print('hi')\n".toByteArray(),
            "data/seed.txt" to "seed".toByteArray(),
        )
        val r = graph.projects.importZip(PocketHostApp.instance.contentResolver, Uri.fromFile(zip), name)
        assertTrue("import failed: $r", r is ProjectManager.CreateResult.Created)
        val id = (r as ProjectManager.CreateResult.Created).project.id.also { created += it }
        assertFalse("data is not kept in the source", File(graph.paths.source(id), "data").exists())
        assertEquals("seed", File(graph.paths.volume(id, "data"), "seed.txt").readText())
        deploy(id)
        val link = File(graph.paths.deploymentApp(id, graph.store.project(id)!!.activeDeploymentId!!), "data")
        assertEquals("the deployment sees the volume", "seed", File(link, "seed.txt").readText())
    }

    @Test
    fun env_file_import_classifies_and_never_keeps_both_kinds() = runBlocking {
        val id = create("worker", "env")
        graph.projects.setEnv(id, "API_TOKEN", "was-plain")
        val parsed = EnvFile.parse("LOG_LEVEL=debug\nAPI_TOKEN=tok-123\nDATABASE_URL=postgres://u:pw@db.example.com/app\nPORT=9999\n")
        val choices = parsed.entries.filter { !it.blocked && it.skipReason == null }
            .map { ProjectManager.EnvChoice(it.name, it.value, it.suggested == EnvFile.Kind.SECRET) }
        assertEquals(listOf("LOG_LEVEL", "API_TOKEN", "DATABASE_URL"), choices.map { it.name })
        assertEquals(1 to 2, graph.projects.applyEnvImport(id, choices))
        assertEquals("debug", graph.projects.env(id).single { it.name == "LOG_LEVEL" }.value)
        assertFalse("a secret replaces the plain variable", graph.projects.env(id).any { it.name == "API_TOKEN" })
        assertEquals(setOf("API_TOKEN", "DATABASE_URL"), graph.projects.secretNames(id).map { it.first }.toSet())
        assertEquals("tok-123", graph.secrets.revealOne(id, "API_TOKEN"))
        assertFalse("values never appear in events", graph.store.events(200).any { it.message.contains("tok-123") })
    }

    @Test
    fun export_writes_a_plain_zip_of_the_volume() = runBlocking {
        val id = create("worker", "exp")
        File(volume(id), "a.txt").writeText("A")
        File(volume(id), "sub").mkdirs()
        File(volume(id), "sub/b.bin").writeBytes(ByteArray(3000) { it.toByte() })
        val out = File(work, "export.zip")
        val stats = out.outputStream().use { graph.dataImports.exportTo(id, "data", it) }
        assertEquals(2, stats.files)
        val names = ZipInputStream(out.inputStream()).use { z -> generateSequence { z.nextEntry }.map { it.name }.toList() }
        assertEquals(setOf("a.txt", "sub/b.bin"), names.toSet())
    }

    @Test
    fun migrate_runs_before_the_new_version_and_a_failure_restores_the_data() = runBlocking {
        val id = create("worker", "mig")
        assertTrue(graph.operations.deploy(id) is Operations.Outcome.Ok)
        graph.supervisor.start(id, profile)
        awaitState(id, WorkloadState.RUNNING)
        val manifest = graph.projects.readSourceFile(id, "pockethost.yaml")!!
        graph.projects.writeSourceFile(id, "pockethost.yaml", manifest + "migrate: python migrate.py\n")
        graph.projects.writeSourceFile(
            id, "migrate.py",
            "import os\nopen(os.path.join(os.environ['POCKETHOST_DATA_DIR'], 'schema.txt'), 'a').write('v2\\n')\n",
        )
        val ok = graph.operations.deploy(id)
        assertTrue("expected success, got $ok", ok is Operations.Outcome.Ok)
        val schema = File(volume(id), "schema.txt")
        assertEquals("v2\n", schema.readText())
        awaitState(id, WorkloadState.RUNNING)
        val v2 = graph.store.project(id)!!.activeDeploymentId

        graph.projects.writeSourceFile(
            id, "migrate.py",
            "import os, sys\nopen(os.path.join(os.environ['POCKETHOST_DATA_DIR'], 'schema.txt'), 'a').write('partial\\n')\nsys.exit(3)\n",
        )
        val failed = graph.operations.deploy(id)
        assertTrue("expected failure, got $failed", failed is Operations.Outcome.Failed && (failed as Operations.Outcome.Failed).message.contains("migration failed"))
        assertEquals("the half-done migration was undone", "v2\n", schema.readText())
        assertEquals("the previous version stays active", v2, graph.store.project(id)!!.activeDeploymentId)
        awaitState(id, WorkloadState.RUNNING)
        Unit
    }

    @Test
    fun an_interrupted_switch_is_repaired_at_startup() = runBlocking {
        val id = create("worker", "crash")
        File(volume(id), "old.txt").writeText("old")
        val root = graph.paths.root(id).toPath()
        val crashing = DirectorySwap(root) { if (it == DirectorySwap.Step.OLD_MOVED_ASIDE) throw Error("simulated process death") }
        val staged = crashing.newStagingDir("import")
        File(staged.toFile(), "new.txt").writeText("new")
        runCatching { crashing.replace(volume(id).toPath(), staged) }
        assertFalse("mid-switch the volume is missing", graph.paths.volume(id, "data").exists())
        val repaired = graph.dataImports.recoverInterrupted()
        assertTrue(repaired.toString(), id in repaired)
        assertEquals("new", File(graph.paths.volume(id, "data"), "new.txt").readText())
        assertFalse(File(graph.paths.volume(id, "data"), "old.txt").exists())
    }
}
