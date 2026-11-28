package dev.pockethost

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.manifest.ResourceProfile
import dev.pockethost.data.DeploymentStatus
import dev.pockethost.deploy.DeploymentManager
import dev.pockethost.project.ProjectManager
import dev.pockethost.supervisor.Supervisor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/**
 * End-to-end behaviour through the real service graph on a real device: real Python processes,
 * the encrypted database, the filesystem layout, health checks, restart policy and rollback.
 */
@RunWith(AndroidJUnit4::class)
class EndToEndTest {

    private val graph: AppGraph = PocketHostApp.instance.graph
    private val created = mutableListOf<String>()
    private val profile = ResourceProfile.PERFORMANCE

    @After
    fun cleanup() = runBlocking {
        for (id in created) {
            runCatching { graph.supervisor.stop(id) }
            runCatching { graph.projects.trash(id) }
            runCatching { graph.projects.purge(id) }
        }
    }

    private fun uniqueName(prefix: String) = "$prefix-${System.nanoTime().toString(36).takeLast(6)}"

    private fun create(template: String, prefix: String): String {
        val r = graph.projects.createFromTemplate(template, uniqueName(prefix))
        assertTrue("create failed: $r", r is ProjectManager.CreateResult.Created)
        val id = (r as ProjectManager.CreateResult.Created).project.id
        created += id
        return id
    }

    private suspend fun deploy(id: String): String {
        val built = graph.deployments.build(id)
        assertTrue("build failed: $built", built is DeploymentManager.BuildResult.Ready)
        val dep = (built as DeploymentManager.BuildResult.Ready).deployment
        graph.deployments.activate(id, dep.id)
        return dep.id
    }

    private suspend fun awaitState(id: String, vararg states: WorkloadState, timeoutMs: Long = 30_000): WorkloadState =
        withTimeout(timeoutMs) {
            graph.supervisor.snapshots.first { snaps -> snaps[id]?.state in states }[id]!!.state
        }

    private fun port(id: String): Int {
        val p = graph.store.project(id)!!
        val dep = graph.deployments.get(p.activeDeploymentId!!)!!
        return graph.deployments.manifestOf(dep)!!.ports.first().port
    }

    private fun get(port: Int, path: String = "/", readTimeoutMs: Int = 5_000): String {
        val c = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        c.connectTimeout = 3_000
        c.readTimeout = readTimeoutMs
        // Never reuse pooled sockets: the template server speaks HTTP/1.0 and closes after each
        // response, and a reused dead socket fails with a reset unrelated to the server's state.
        c.setRequestProperty("Connection", "close")
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    /** One request on a brand-new socket. Returns the raw response or throws on timeout. */
    private fun rawGet(port: Int, path: String, readTimeoutMs: Int): String =
        java.net.Socket().use { s ->
            s.connect(java.net.InetSocketAddress("127.0.0.1", port), 3_000)
            s.soTimeout = readTimeoutMs
            s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray())
            s.getInputStream().bufferedReader().readText()
        }

    private fun writeSource(id: String, rel: String, content: String) = graph.projects.writeSourceFile(id, rel, content)

    @Test
    fun http_api_deploys_serves_and_persists_across_restart() = runBlocking {
        val id = create("http-api", "api")
        deploy(id)
        assertEquals(Supervisor.StartResult.Started, graph.supervisor.start(id, profile))
        assertEquals(WorkloadState.RUNNING, awaitState(id, WorkloadState.RUNNING, WorkloadState.FAILED, WorkloadState.DEGRADED))

        val port = port(id)
        assertTrue(get(port).contains("\"visits\": 1"))
        assertTrue(get(port).contains("\"visits\": 2"))

        graph.supervisor.stop(id)
        assertEquals(WorkloadState.STOPPED, graph.supervisor.snapshot(id)!!.state)

        assertEquals(Supervisor.StartResult.Started, graph.supervisor.start(id, profile))
        awaitState(id, WorkloadState.RUNNING)
        assertTrue("counter must survive a restart", get(port).contains("\"visits\": 3"))

        // Integrity: the deployed snapshot matches its checksum manifest.
        val depId = graph.store.project(id)!!.activeDeploymentId!!
        assertEquals(emptyList<String>(), graph.deployments.verify(id, depId))
    }

    @Test
    fun duplicate_start_is_prevented() = runBlocking {
        val id = create("worker", "dup")
        deploy(id)
        assertEquals(Supervisor.StartResult.Started, graph.supervisor.start(id, profile))
        assertEquals(Supervisor.StartResult.AlreadyRunning, graph.supervisor.start(id, profile))
        awaitState(id, WorkloadState.RUNNING)
        graph.supervisor.stop(id)
    }

    @Test
    fun crashing_workload_is_restarted_by_policy() = runBlocking {
        val id = create("worker", "crash")
        writeSource(
            id, "pockethost.yaml",
            "name: ${graph.store.project(id)!!.name}\nruntime: python\nentrypoint: worker.py\n" +
                "restart:\n  policy: on-failure\n  maxRetries: 5\n  backoffBaseSeconds: 1\n  backoffMaxSeconds: 2\n",
        )
        writeSource(
            id, "worker.py",
            """
            import os, sys, time
            marker = os.path.join(os.environ["POCKETHOST_DATA_DIR"], "crashed-once")
            if not os.path.exists(marker):
                open(marker, "w").write("1")
                print("crashing on purpose", flush=True)
                sys.exit(3)
            print("second run ok", flush=True)
            time.sleep(600)
            """.trimIndent(),
        )
        deploy(id)
        graph.supervisor.start(id, profile)
        withTimeout(30_000) {
            graph.supervisor.snapshots.first { (it[id]?.restartCount ?: 0) >= 1 && it[id]?.state == WorkloadState.RUNNING }
        }
        val snap = graph.supervisor.snapshot(id)!!
        assertEquals(1, snap.restartCount)
        delay(1_000)
        graph.logs.flush()
        val lines = graph.logs.recent(id).map { it.message }
        assertTrue(lines.any { it.contains("crashing on purpose") })
        assertTrue(lines.any { it.contains("second run ok") })
        graph.supervisor.stop(id)
    }

    @Test
    fun secrets_are_injected_but_never_logged() = runBlocking {
        val id = create("blank", "secret")
        val token = "sk-live-" + System.nanoTime().toString(16) + "abcdef"
        graph.projects.setSecret(id, "API_TOKEN", token)
        writeSource(
            id, "main.py",
            """
            import os
            v = os.environ.get("API_TOKEN", "")
            print("token length", len(v), flush=True)
            print("leaking:", v, flush=True)
            """.trimIndent(),
        )
        deploy(id)
        graph.supervisor.start(id, profile)
        awaitState(id, WorkloadState.STOPPED, WorkloadState.FAILED)
        delay(500)
        graph.logs.flush()

        val live = graph.logs.recent(id).map { it.message }
        assertTrue("secret must be injected", live.any { it.contains("token length ${token.length}") })
        assertFalse("secret must not appear in live logs", live.any { it.contains(token) })
        assertTrue(live.any { it.contains("REDACTED") })

        val stored = graph.store.logs(id).map { it.message }
        assertFalse("secret must not appear in stored logs", stored.any { it.contains(token) })
        val events = graph.store.events(500).map { it.message }
        assertFalse("secret must not appear in events", events.any { it.contains(token) })
    }

    @Test
    fun guard_blocks_access_to_other_projects_and_app_secrets() = runBlocking {
        val victim = create("blank", "victim")
        val victimFile = File(graph.paths.volume(victim, "data").apply { mkdirs() }, "private.txt").apply { writeText("victim-data") }
        val keysDir = File(PocketHostApp.instance.filesDir, "keys")

        val snoop = create("blank", "snoop")
        writeSource(
            snoop, "main.py",
            """
            import os
            def attempt(label, fn):
                try:
                    fn()
                    print(label, "LEAK", flush=True)
                except PermissionError as e:
                    # Only the guard's own refusal counts; the OS allows same-UID access.
                    print(label, "BLOCKED" if "PocketHost" in str(e) else "OS-DENIED", flush=True)
                except Exception as e:
                    print(label, "ERROR", type(e).__name__, flush=True)
            attempt("other-project", lambda: open(${pyStr(victimFile.absolutePath)}).read())
            attempt("app-keys", lambda: os.listdir(${pyStr(keysDir.absolutePath)}))
            attempt("app-database", lambda: open(${pyStr(PocketHostApp.instance.getDatabasePath("pockethost.db").absolutePath)}, "rb").read(16))
            stdlib = os.path.dirname(os.__file__)
            attempt("runtime-write", lambda: open(os.path.join(stdlib, "pockethost-probe.pth"), "w").write("x"))
            attempt("guard-write", lambda: open(${pyStr(File(PocketHostApp.instance.filesDir, "runtime/guard/sitecustomize.py").absolutePath)}, "a").write("#"))
            attempt("proc-environ", lambda: open("/proc/%d/environ" % os.getppid(), "rb").read())
            attempt("sqlite-other", lambda: __import__("sqlite3").connect(${pyStr(File(victimFile.parentFile, "data.db").absolutePath)}).execute("create table t(x)"))
            print("own-environ", len(open("/proc/self/environ", "rb").read()) > 0, flush=True)
            print("runtime-read", len(open(os.path.join(stdlib, "os.py")).read()) > 0, flush=True)
            own = os.path.join(os.environ["POCKETHOST_DATA_DIR"], "mine.txt")
            open(own, "w").write("ok")
            print("own-volume", open(own).read(), flush=True)
            """.trimIndent(),
        )
        deploy(snoop)
        graph.supervisor.start(snoop, profile)
        awaitState(snoop, WorkloadState.STOPPED, WorkloadState.FAILED)
        delay(500)
        val lines = graph.logs.recent(snoop).map { it.message }
        assertTrue("other project's file must be blocked: $lines", lines.contains("other-project BLOCKED"))
        assertTrue("key directory must be blocked: $lines", lines.contains("app-keys BLOCKED"))
        assertTrue("database must be blocked: $lines", lines.contains("app-database BLOCKED"))
        assertTrue("shared runtime must be read-only: $lines", lines.contains("runtime-write BLOCKED"))
        assertTrue("guard file must be read-only: $lines", lines.contains("guard-write BLOCKED"))
        assertTrue("shared runtime must stay readable: $lines", lines.contains("runtime-read True"))
        assertTrue("another process's environment must be blocked: $lines", lines.contains("proc-environ BLOCKED"))
        assertTrue("another project's SQLite files must be blocked: $lines", lines.contains("sqlite-other BLOCKED"))
        assertFalse("no database may be created in the other project", File(victimFile.parentFile, "data.db").exists())
        assertTrue("own environment must stay readable: $lines", lines.contains("own-environ True"))
        assertTrue("own volume must work: $lines", lines.contains("own-volume ok"))
        assertEquals("victim-data", victimFile.readText())
    }

    /**
     * The dependency pipeline end to end without internet: pip (from the bundled wheel) installs
     * a local wheel named in requirements.txt into the deployment's dependency directory, under
     * the filesystem guard, and the workload imports it.
     */
    @Test
    fun dependencies_install_with_pip_and_are_importable() = runBlocking {
        val id = create("blank", "deps")
        val wheel = File(graph.paths.source(id), "wheels/tinypkg-1.0-py3-none-any.whl")
        writeWheel(wheel, "tinypkg", "1.0", mapOf("tinypkg/__init__.py" to "VALUE = 42\n"))
        writeSource(id, "requirements.txt", "--no-index\n--find-links wheels\ntinypkg==1.0\n")
        writeSource(
            id, "main.py",
            """
            import tinypkg
            print("tinypkg", tinypkg.VALUE, tinypkg.__file__, flush=True)
            """.trimIndent(),
        )
        deploy(id)
        graph.supervisor.start(id, profile)
        awaitState(id, WorkloadState.STOPPED, WorkloadState.FAILED, timeoutMs = 60_000)
        delay(500)
        graph.logs.flush()
        val lines = graph.logs.recent(id).map { it.message }
        val hit = lines.firstOrNull { it.startsWith("tinypkg 42 ") }
        assertNotNull("the installed package must be importable: $lines", hit)
        assertTrue("it must come from the deployment's dependency directory: $hit", hit!!.contains("/deps/"))
    }

    /** When a workload stops, processes it started must stop with it (whole process group). */
    @Test
    fun stopping_a_workload_also_stops_the_processes_it_started() = runBlocking {
        val id = create("blank", "group")
        writeSource(
            id, "main.py",
            """
            import subprocess, sys, time
            child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(600)"])
            print("child-pid", child.pid, flush=True)
            time.sleep(600)
            """.trimIndent(),
        )
        deploy(id)
        graph.supervisor.start(id, profile)
        awaitState(id, WorkloadState.RUNNING)
        val childPid = withTimeout(20_000) {
            var pid: Long? = null
            while (pid == null) {
                graph.logs.flush()
                pid = graph.logs.recent(id).map { it.message }.firstOrNull { it.startsWith("child-pid ") }?.substringAfter(' ')?.trim()?.toLongOrNull()
                if (pid == null) delay(250)
            }
            pid
        }
        assertTrue("child must be running before the stop", File("/proc/$childPid").exists())
        graph.supervisor.stop(id)
        withTimeout(15_000) { while (File("/proc/$childPid").exists()) delay(200) }
        assertFalse("child process must not outlive its workload", File("/proc/$childPid").exists())
    }

    /** Writes a minimal valid pure-Python wheel (zip with METADATA, WHEEL and a hashed RECORD). */
    private fun writeWheel(target: File, name: String, version: String, files: Map<String, String>) {
        target.parentFile!!.mkdirs()
        val distInfo = "$name-$version.dist-info"
        val entries = LinkedHashMap<String, ByteArray>()
        files.forEach { (path, text) -> entries[path] = text.toByteArray() }
        entries["$distInfo/METADATA"] = "Metadata-Version: 2.1\nName: $name\nVersion: $version\n".toByteArray()
        entries["$distInfo/WHEEL"] = "Wheel-Version: 1.0\nGenerator: pockethost-test\nRoot-Is-Purelib: true\nTag: py3-none-any\n".toByteArray()
        val record = StringBuilder()
        for ((path, bytes) in entries) {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            val b64 = android.util.Base64.encodeToString(digest, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
            record.append("$path,sha256=$b64,${bytes.size}\n")
        }
        record.append("$distInfo/RECORD,,\n")
        entries["$distInfo/RECORD"] = record.toString().toByteArray()
        java.util.zip.ZipOutputStream(target.outputStream()).use { zip ->
            for ((path, bytes) in entries) {
                zip.putNextEntry(java.util.zip.ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    @Test
    fun pause_freezes_and_resume_continues_a_real_process() = runBlocking {
        val id = create("http-api", "pause")
        deploy(id)
        graph.supervisor.start(id, profile)
        awaitState(id, WorkloadState.RUNNING)
        val port = port(id)
        assertTrue(get(port, "/healthz").contains("ok"))

        val pid = graph.supervisor.snapshot(id)!!.pid
        assertNotNull("supervisor must know the real PID", pid)
        assertTrue("PID must be valid, was $pid", pid!! > 0)
        assertTrue("PID must be the launcher process", graph.device.processMatches(pid, "libpocketpython"))

        assertTrue(graph.supervisor.pause(id))
        assertEquals(WorkloadState.PAUSED, graph.supervisor.snapshot(id)!!.state)
        val procState = java.io.File("/proc/$pid/stat").readText().substringAfterLast(") ").first()
        assertEquals("kernel must report the process as stopped", 'T', procState)
        // The kernel still completes the TCP handshake for a stopped process, but nothing answers.
        var timedOut = false
        try {
            rawGet(port, "/healthz", readTimeoutMs = 1_500)
        } catch (e: SocketTimeoutException) {
            timedOut = true
        }
        assertTrue("a SIGSTOPped server must not respond", timedOut)

        assertTrue(graph.supervisor.resume(id))
        assertEquals(WorkloadState.RUNNING, graph.supervisor.snapshot(id)!!.state)
        assertTrue("a resumed server answers again", rawGet(port, "/healthz", readTimeoutMs = 5_000).contains("200"))
        graph.supervisor.stop(id)
    }

    @Test
    fun failed_deploy_rolls_back_automatically() = runBlocking {
        val id = create("http-api", "rollback")
        val v1 = deploy(id)
        graph.supervisor.start(id, profile)
        awaitState(id, WorkloadState.RUNNING)
        val port = port(id)

        // v2 crashes at start-up.
        val original = graph.projects.readSourceFile(id, "main.py")!!
        writeSource(id, "main.py", "raise SystemExit('v2 is broken')\n$original")
        val outcome = graph.operations.deploy(id)
        assertTrue("expected rollback failure outcome, got $outcome", outcome is Operations.Outcome.Failed)

        val project = graph.store.project(id)!!
        assertEquals("v1 must be active again", v1, project.activeDeploymentId)
        val v2 = graph.deployments.history(id).first { it.version == 2 }
        assertEquals(DeploymentStatus.FAILED, v2.status)
        assertNotNull(v2.message)
        assertTrue(v2.message!!.contains("rolled back"))

        awaitState(id, WorkloadState.RUNNING)
        assertTrue("v1 serves again after rollback", get(port).contains("Hello from PocketHost"))
        // The data from before the deploy is offered for restore, not restored automatically.
        val offer = graph.dataRecords.restoreOffer(id)
        assertNotNull("a restore offer must be recorded", offer)
        assertEquals(2, offer!!.failedVersion)
        assertNotNull("its snapshot must exist", graph.snapshots.get(id, offer.snapshotId))
        graph.supervisor.stop(id)
    }

    private fun pyStr(s: String) = "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"
}
