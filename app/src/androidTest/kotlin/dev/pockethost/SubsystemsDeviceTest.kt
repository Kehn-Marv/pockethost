package dev.pockethost

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.pockethost.core.gateway.GatewayServer
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.manifest.ResourceProfile
import dev.pockethost.core.reliability.FailureCategory
import dev.pockethost.core.reliability.JobEngine
import dev.pockethost.core.reliability.JobProcessorLogic
import dev.pockethost.core.reliability.JobRecord
import dev.pockethost.core.reliability.JobStatus
import dev.pockethost.core.reliability.JobType
import dev.pockethost.core.reliability.RetryPolicy
import dev.pockethost.core.telegram.TelegramDelivery
import dev.pockethost.deploy.DeploymentManager
import dev.pockethost.jobs.SqlJobStore
import dev.pockethost.project.ProjectManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Device-only behaviour of the subsystems added on top of the core: Keystore-backed TLS for the LAN
 * gateway, encrypted backup and restore, data snapshots, the durable job queue on the encrypted
 * database, and the Telegram template bot handling an update.
 */
@RunWith(AndroidJUnit4::class)
class SubsystemsDeviceTest {

    private val graph = PocketHostApp.instance.graph
    private val created = mutableListOf<String>()

    @After
    fun cleanup() = runBlocking {
        for (id in created) {
            runCatching { graph.supervisor.stop(id) }
            runCatching { graph.projects.trash(id) }
            runCatching { graph.projects.purge(id) }
        }
    }

    private fun create(template: String, prefix: String): String {
        val r = graph.projects.createFromTemplate(template, "$prefix-${System.nanoTime().toString(36).takeLast(6)}")
        val id = (r as ProjectManager.CreateResult.Created).project.id
        created += id
        return id
    }

    private suspend fun deployAndRun(id: String): Int {
        val built = graph.deployments.build(id) as DeploymentManager.BuildResult.Ready
        graph.deployments.activate(id, built.deployment.id)
        graph.supervisor.start(id, ResourceProfile.PERFORMANCE)
        withTimeout(30_000) { graph.supervisor.snapshots.first { it[id]?.state == WorkloadState.RUNNING } }
        return built.manifest.ports.first().port
    }

    @Test
    fun lan_gateway_serves_tls_with_a_keystore_key_and_enforces_the_token() = runBlocking {
        val id = create("http-api", "tls")
        deployAndRun(id)
        val project = graph.store.project(id)!!
        val token = graph.network.accessToken(id)
        // Same TLS factory and handler the LAN listener uses, bound to loopback for the test.
        // getLoopbackAddress() is ::1 on Android; bind the IPv4 loopback explicitly.
        val server = GatewayServer(InetAddress.getByName("127.0.0.1"), 0, graph.network.handler(project), socketFactory = graph.network.tlsFactory()).start()
        try {
            val fingerprint = graph.network.certificateFingerprint()
            assertNotNull(fingerprint)
            var seen: String? = null
            val pinning = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                    seen = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded).joinToString(":") { "%02X".format(it) }
                    if (seen != fingerprint) throw java.security.cert.CertificateException("fingerprint mismatch")
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(pinning), null) }

            fun request(auth: String?): String {
                val s = ctx.socketFactory.createSocket("127.0.0.1", server.boundPort) as SSLSocket
                s.use {
                    it.soTimeout = 10_000
                    it.startHandshake()
                    val headers = auth?.let { a -> "Authorization: $a\r\n" } ?: ""
                    it.outputStream.write("GET / HTTP/1.1\r\nHost: phone\r\n$headers\r\n".toByteArray())
                    it.outputStream.flush()
                    return it.inputStream.readBytes().decodeToString()
                }
            }

            assertTrue("no token -> 401", request(null).startsWith("HTTP/1.1 401"))
            val ok = request("Bearer $token")
            assertTrue("token -> workload response, got: ${ok.take(120)}", ok.startsWith("HTTP/1.0 200") || ok.startsWith("HTTP/1.1 200"))
            assertTrue(ok.contains("Hello from PocketHost"))
            assertEquals("client saw the pinned certificate", fingerprint, seen)
        } finally {
            server.close()
        }
    }

    @Test
    fun encrypted_backup_round_trips_files_env_and_opt_in_secrets() {
        val id = create("worker", "bk")
        File(graph.paths.volume(id, "data").apply { mkdirs() }, "state.json").writeText("{\"runs\":41}")
        graph.projects.setEnv(id, "MODE", "prod")
        graph.projects.setSecret(id, "API_KEY", "sk-backup-secret-123456")

        val withSecrets = ByteArrayOutputStream()
        graph.backups.create(withSecrets, listOf(id), "backup passphrase 42".toCharArray(), includeSecrets = true, iterations = 100_000)
        val withoutSecrets = ByteArrayOutputStream()
        graph.backups.create(withoutSecrets, listOf(id), "backup passphrase 42".toCharArray(), includeSecrets = false, iterations = 100_000)
        assertFalse("backup bytes must not contain plaintext", String(withSecrets.toByteArray(), Charsets.ISO_8859_1).contains("sk-backup-secret"))

        val work = File(PocketHostApp.instance.cacheDir, "restore-test")
        val r1 = graph.backups.restore(ByteArrayInputStream(withSecrets.toByteArray()), "backup passphrase 42".toCharArray(), work)
        val restoredId = graph.store.projectByName(r1.restored.single())!!.id
        created += restoredId
        assertEquals("{\"runs\":41}", File(graph.paths.volume(restoredId, "data"), "state.json").readText())
        assertEquals("prod", graph.projects.env(restoredId).single { it.name == "MODE" }.value)
        assertEquals("sk-backup-secret-123456", graph.secrets.revealOne(restoredId, "API_KEY"))
        assertTrue(File(graph.paths.source(restoredId), "worker.py").exists())

        val r2 = graph.backups.restore(ByteArrayInputStream(withoutSecrets.toByteArray()), "backup passphrase 42".toCharArray(), work)
        val restored2 = graph.store.projectByName(r2.restored.single())!!.id
        created += restored2
        assertFalse(r2.includedSecrets)
        assertEquals(null, graph.secrets.revealOne(restored2, "API_KEY"))

        val wrong = runCatching { graph.backups.restore(ByteArrayInputStream(withSecrets.toByteArray()), "not the passphrase".toCharArray(), work) }
        assertTrue(wrong.exceptionOrNull() is dev.pockethost.core.backup.BackupFormat.WrongPassphraseException)
    }

    @Test
    fun data_snapshot_restores_previous_contents_and_keeps_a_safety_copy() {
        val id = create("worker", "snap")
        val f = File(graph.paths.volume(id, "data").apply { mkdirs() }, "state.json")
        f.writeText("v1")
        val s1 = graph.snapshots.create(id)
        f.writeText("v2-corrupted")
        graph.snapshots.restore(id, s1.id)
        assertEquals("v1", f.readText())
        assertTrue("a safety snapshot of v2 must exist", graph.snapshots.list(id).size >= 2)
        assertEquals(emptyList<String>(), graph.snapshots.verify(id, s1.id))
    }

    @Test
    fun durable_jobs_on_the_encrypted_database_dedupe_retry_and_recover() = runBlocking {
        val store = SqlJobStore(graph.store)
        val runs = AtomicInteger()
        val type = JobType("test.flaky", handler = { _, _ ->
            if (runs.incrementAndGet() == 1) JobProcessorLogic.Outcome.Failure(FailureCategory.TRANSIENT, "first attempt fails")
            else JobProcessorLogic.Outcome.Success
        }, retry = RetryPolicy(maxAttempts = 3, baseDelayMillis = 1, maxDelayMillis = 1, jitter = RetryPolicy.Jitter.NONE))
        val engine = JobEngine(store, listOf(type), CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val key = "test-${System.nanoTime()}"
        assertTrue(engine.submit("prj_test", "test.flaky", payload = "x", idempotencyKey = key, idempotent = true))
        assertFalse("duplicate key is rejected by the database", engine.submit("prj_test", "test.flaky", idempotencyKey = key))
        engine.runDue()
        Thread.sleep(20)
        engine.runDue()
        val job = graph.store.jobs(50).first { it.idempotencyKey == key }
        assertEquals(JobStatus.SUCCEEDED, job.status)
        assertEquals(2, job.attempt)

        // A job left RUNNING by a "previous process" is recovered.
        val orphan = JobRecord("job_orphan_${System.nanoTime()}", "prj_test", "test.flaky", idempotent = false,
            status = JobStatus.RUNNING, attempt = 1, createdAt = 0, leaseExpiresAt = Long.MAX_VALUE, idempotencyKey = "orphan-$key")
        graph.store.insertJobIfAbsent(orphan, null)
        engine.recoverAfterRestart()
        assertEquals(JobStatus.DEAD_LETTER, graph.store.job(orphan.id)!!.first.status)
    }

    @Test
    fun telegram_template_bot_handles_an_update_and_returns_a_reply() = runBlocking {
        val id = create("telegram-bot", "tg")
        val port = deployAndRun(id)
        val update = """{"update_id":777,"message":{"message_id":1,"text":"ping","chat":{"id":4242,"type":"private"}}}"""
        val r = TelegramDelivery().deliver(port, "/telegram", "default", 777, update)
        assertEquals(JobProcessorLogic.Outcome.Success, r.outcome)
        assertEquals("sendMessage", r.replyMethod)
        assertTrue(r.replyParams.toString().contains("You said: ping"))
        assertTrue(r.replyParams.toString().contains("4242"))
    }
}
