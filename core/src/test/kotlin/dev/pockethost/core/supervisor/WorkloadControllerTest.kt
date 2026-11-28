package dev.pockethost.core.supervisor

import dev.pockethost.core.crypto.SecretRedactor
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.log.LogEntry
import dev.pockethost.core.log.LogLevel
import dev.pockethost.core.log.LogSource
import dev.pockethost.core.manifest.HealthSpec
import dev.pockethost.core.manifest.HealthType
import dev.pockethost.core.manifest.Manifest
import dev.pockethost.core.manifest.PortSpec
import dev.pockethost.core.manifest.RestartPolicyKind
import dev.pockethost.core.manifest.RestartSpec
import dev.pockethost.core.runtime.ExecSpec
import dev.pockethost.core.runtime.ExecutionBackend
import dev.pockethost.core.runtime.OutputLine
import dev.pockethost.core.runtime.PosixSignal
import dev.pockethost.core.runtime.ProcessHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class WorkloadControllerTest {

    // region fakes

    private class FakeHandle(override val pid: Long) : ProcessHandle {
        private val exit = CompletableDeferred<Int>()
        private val channel = Channel<OutputLine>(Channel.UNLIMITED)
        val signals = CopyOnWriteArrayList<PosixSignal>()

        override val isAlive: Boolean get() = !exit.isCompleted
        override val output: Flow<OutputLine> = channel.receiveAsFlow()

        fun emit(text: String, stream: OutputLine.Stream = OutputLine.Stream.STDOUT) {
            channel.trySend(OutputLine(stream, text, 0))
        }

        fun exitWith(code: Int) {
            if (exit.complete(code)) channel.close()
        }

        override suspend fun awaitExit(): Int = exit.await()

        override fun signal(signal: PosixSignal): Boolean {
            if (!isAlive) return false
            signals += signal
            if (signal == PosixSignal.SIGKILL) exitWith(137)
            return true
        }

        override suspend fun terminate(graceMillis: Long) {
            if (!isAlive) return
            signals += PosixSignal.SIGTERM
            exitWith(143)
        }
    }

    private class FakeBackend : ExecutionBackend {
        val launched = CopyOnWriteArrayList<FakeHandle>()
        var failLaunches = false
        override val id = "fake"
        override val isolationDescription = "fake"
        override fun isAvailable() = true
        override suspend fun launch(spec: ExecSpec): ProcessHandle {
            if (failLaunches) throw IOException("exec failed")
            return FakeHandle(launched.size + 1L).also { launched += it }
        }
    }

    private class RecordingListener : WorkloadListener {
        val states = CopyOnWriteArrayList<WorkloadState>()
        val logs = CopyOnWriteArrayList<LogEntry>()
        val events = CopyOnWriteArrayList<String>()
        override fun onSnapshot(snapshot: WorkloadSnapshot) {
            if (states.lastOrNull() != snapshot.state) states += snapshot.state
        }
        override fun onLog(projectId: String, deploymentId: String?, entry: LogEntry) { logs += entry }
        override fun onEvent(projectId: String, level: LogLevel, kind: String, message: String) { events += kind }
    }

    private class ScriptedProbe(var healthy: Boolean = true) : HealthProbe {
        override suspend fun check(spec: HealthSpec, port: Int): Boolean = healthy
    }

    // endregion

    private val spec = ExecSpec("/bin/fake", emptyList(), "/tmp", emptyMap())
    private val timing = WorkloadController.Timing(
        stopGraceMillis = 1_000,
        startupPollMillis = 100,
        noHealthSettleMillis = 500,
        stableAfterMillis = 60_000,
        memorySampleMillis = 1_000,
        startupWindowExtraMillis = 2_000,
    )

    private fun manifest(
        policy: RestartPolicyKind = RestartPolicyKind.ON_FAILURE,
        maxRetries: Int = 5,
        health: HealthSpec = HealthSpec(),
    ) = Manifest(
        name = "demo",
        entrypoint = "main.py",
        ports = listOf(PortSpec("http", 8080)),
        health = health,
        restart = RestartSpec(policy = policy, maxRetries = maxRetries, backoffBaseSeconds = 1, backoffMaxSeconds = 2),
    )

    private fun TestScope.controller(
        backend: FakeBackend,
        listener: RecordingListener,
        probe: HealthProbe = ScriptedProbe(),
    ) = WorkloadController(
        projectId = "p1",
        backend = backend,
        listener = listener,
        scope = backgroundScope,
        healthProbe = probe,
        timing = timing,
        random = Random(1),
    )

    @Test
    fun `starts, reports running, and stops gracefully`() = runTest {
        val backend = FakeBackend()
        val listener = RecordingListener()
        val c = controller(backend, listener)

        assertTrue(c.start(LaunchPlan("d1", spec, manifest())))
        runCurrent()
        assertEquals(WorkloadState.STARTING, c.state.value.state)
        advanceTimeBy(600); runCurrent()
        assertEquals(WorkloadState.RUNNING, c.state.value.state)
        assertEquals(1L, c.state.value.pid)

        c.stop()
        assertEquals(WorkloadState.STOPPED, c.state.value.state)
        assertTrue(backend.launched.single().signals.contains(PosixSignal.SIGTERM))
        assertTrue(listener.states.containsAll(listOf(WorkloadState.PREPARING, WorkloadState.STARTING, WorkloadState.RUNNING, WorkloadState.STOPPING, WorkloadState.STOPPED)))
    }

    @Test
    fun `start leaves the resting state before it returns`() = runTest {
        // Regression: a deploy waits for the restarted workload to settle. If start() returned while
        // the state was still the previous run's STOPPED, that wait ended at once and a healthy
        // version was rolled back.
        val backend = FakeBackend()
        val c = controller(backend, RecordingListener())
        c.start(LaunchPlan("d1", spec, manifest()))
        advanceTimeBy(600); runCurrent()
        c.stop()
        assertEquals(WorkloadState.STOPPED, c.state.value.state)
        assertTrue(c.start(LaunchPlan("d2", spec, manifest())))
        // No runCurrent(): the run loop has not been scheduled yet.
        assertEquals(WorkloadState.PREPARING, c.state.value.state)
        c.stop()
    }

    @Test
    fun `duplicate start is rejected while running`() = runTest {
        val backend = FakeBackend()
        val c = controller(backend, RecordingListener())
        assertTrue(c.start(LaunchPlan("d1", spec, manifest())))
        runCurrent()
        assertFalse(c.start(LaunchPlan("d1", spec, manifest())))
        assertEquals(1, backend.launched.size)
        c.stop()
    }

    @Test
    fun `crash under on-failure restarts after backoff`() = runTest {
        val backend = FakeBackend()
        val listener = RecordingListener()
        val c = controller(backend, listener)
        c.start(LaunchPlan("d1", spec, manifest()))
        advanceTimeBy(600); runCurrent()
        assertEquals(WorkloadState.RUNNING, c.state.value.state)

        backend.launched[0].exitWith(1)
        runCurrent()
        assertEquals(WorkloadState.RETRY_WAIT, c.state.value.state)
        assertEquals(1, c.state.value.restartCount)

        advanceTimeBy(3_000); runCurrent()
        assertEquals(2, backend.launched.size)
        advanceTimeBy(600); runCurrent()
        assertEquals(WorkloadState.RUNNING, c.state.value.state)
        assertTrue(listener.events.contains("restart_scheduled"))
        c.stop()
    }

    @Test
    fun `clean exit under on-failure completes as stopped`() = runTest {
        val backend = FakeBackend()
        val c = controller(backend, RecordingListener())
        c.start(LaunchPlan("d1", spec, manifest()))
        advanceTimeBy(600); runCurrent()
        backend.launched[0].exitWith(0)
        runCurrent()
        assertEquals(WorkloadState.STOPPED, c.state.value.state)
        assertEquals(1, backend.launched.size)
    }

    @Test
    fun `crash loop gives up and fails`() = runTest {
        val backend = FakeBackend()
        val listener = RecordingListener()
        val c = controller(backend, listener)
        c.start(LaunchPlan("d1", spec, manifest(policy = RestartPolicyKind.ALWAYS, maxRetries = 2)))
        repeat(3) {
            runCurrent()
            backend.launched.last().exitWith(1)
            runCurrent()
            advanceTimeBy(3_000); runCurrent()
        }
        assertEquals(WorkloadState.FAILED, c.state.value.state)
        assertEquals(3, backend.launched.size) // first run + 2 retries
        assertTrue(listener.events.contains("crash_loop"))
    }

    @Test
    fun `never policy fails on crash without restarting`() = runTest {
        val backend = FakeBackend()
        val c = controller(backend, RecordingListener())
        c.start(LaunchPlan("d1", spec, manifest(policy = RestartPolicyKind.NEVER)))
        advanceTimeBy(600); runCurrent()
        backend.launched[0].exitWith(2)
        runCurrent()
        assertEquals(WorkloadState.FAILED, c.state.value.state)
        assertEquals(1, backend.launched.size)
    }

    @Test
    fun `secret values are redacted from captured output`() = runTest {
        val backend = FakeBackend()
        val listener = RecordingListener()
        val c = controller(backend, listener)
        val redactor = SecretRedactor(listOf("tg-token-123456789"))
        c.start(LaunchPlan("d1", spec, manifest(), redactor = redactor))
        runCurrent()
        backend.launched[0].emit("connecting with tg-token-123456789 now")
        backend.launched[0].emit("Traceback (most recent call last):", OutputLine.Stream.STDERR)
        runCurrent()
        val workloadLines = listener.logs.filter { it.source != LogSource.SYSTEM }
        assertTrue(workloadLines.none { it.message.contains("tg-token-123456789") })
        assertTrue(workloadLines.any { it.message.contains("REDACTED") })
        assertEquals(LogLevel.ERROR, workloadLines.last().level)
        c.stop()
    }

    @Test
    fun `health check gates running and detects degradation and recovery`() = runTest {
        val backend = FakeBackend()
        val probe = ScriptedProbe(healthy = false)
        val health = HealthSpec(type = HealthType.HTTP, path = "/healthz", port = "http", intervalSeconds = 10, timeoutSeconds = 2, gracePeriodSeconds = 1, unhealthyThreshold = 2)
        val c = controller(backend, RecordingListener(), probe)
        c.start(LaunchPlan("d1", spec, manifest(health = health), healthPort = 8080))
        advanceTimeBy(500); runCurrent()
        assertEquals(WorkloadState.STARTING, c.state.value.state)

        probe.healthy = true
        advanceTimeBy(200); runCurrent()
        assertEquals(WorkloadState.RUNNING, c.state.value.state)

        probe.healthy = false
        advanceTimeBy(10_000); runCurrent()
        assertEquals("one failure is below threshold", WorkloadState.RUNNING, c.state.value.state)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(WorkloadState.DEGRADED, c.state.value.state)

        probe.healthy = true
        advanceTimeBy(10_000); runCurrent()
        assertEquals(WorkloadState.RUNNING, c.state.value.state)
        c.stop()
    }

    @Test
    fun `never healthy during startup window becomes degraded`() = runTest {
        val backend = FakeBackend()
        val health = HealthSpec(type = HealthType.TCP, port = "http", intervalSeconds = 10, timeoutSeconds = 2, gracePeriodSeconds = 1)
        val c = controller(backend, RecordingListener(), ScriptedProbe(healthy = false))
        c.start(LaunchPlan("d1", spec, manifest(health = health), healthPort = 8080))
        advanceTimeBy(3_500); runCurrent()
        assertEquals(WorkloadState.DEGRADED, c.state.value.state)
        c.stop()
    }

    @Test
    fun `preparation failure ends in failed with the reason`() = runTest {
        val backend = FakeBackend()
        val listener = RecordingListener()
        val c = controller(backend, listener)
        c.start { throw IllegalStateException("pip exited with code 1") }
        runCurrent()
        assertEquals(WorkloadState.FAILED, c.state.value.state)
        assertEquals("pip exited with code 1", c.state.value.lastError)
        assertTrue(backend.launched.isEmpty())
        assertTrue(listener.events.contains("prepare_failed"))
    }

    @Test
    fun `pause and resume deliver stop and continue signals`() = runTest {
        val backend = FakeBackend()
        val c = controller(backend, RecordingListener())
        c.start(LaunchPlan("d1", spec, manifest()))
        advanceTimeBy(600); runCurrent()
        assertTrue(c.pause())
        assertEquals(WorkloadState.PAUSED, c.state.value.state)
        assertTrue(c.resume())
        assertEquals(WorkloadState.RUNNING, c.state.value.state)
        val sigs = backend.launched.single().signals
        assertEquals(listOf(PosixSignal.SIGSTOP, PosixSignal.SIGCONT), sigs.toList())
        c.stop()
        assertEquals(WorkloadState.STOPPED, c.state.value.state)
    }

    @Test
    fun `launch failure is treated as exit 127 and retried`() = runTest {
        val backend = FakeBackend().apply { failLaunches = true }
        val c = controller(backend, RecordingListener())
        c.start(LaunchPlan("d1", spec, manifest()))
        runCurrent()
        assertEquals(WorkloadState.RETRY_WAIT, c.state.value.state)
        assertEquals(127, c.state.value.lastExitCode)
        backend.failLaunches = false
        advanceTimeBy(3_000); runCurrent()
        assertEquals(1, backend.launched.size)
        c.stop()
    }

    @Test
    fun `stop during retry wait cancels the pending restart`() = runTest {
        val backend = FakeBackend()
        val c = controller(backend, RecordingListener())
        c.start(LaunchPlan("d1", spec, manifest()))
        advanceTimeBy(600); runCurrent()
        backend.launched[0].exitWith(1)
        runCurrent()
        assertEquals(WorkloadState.RETRY_WAIT, c.state.value.state)
        val stopper = launch { c.stop() }
        runCurrent()
        stopper.join()
        advanceTimeBy(10_000); runCurrent()
        assertEquals(WorkloadState.STOPPED, c.state.value.state)
        assertEquals(1, backend.launched.size)
    }

    @Test
    fun `exit descriptions decode signals`() {
        assertEquals("exit code 143 (terminated by SIGTERM)", WorkloadController.describeExit(143))
        assertEquals("exit code 137 (terminated by SIGKILL)", WorkloadController.describeExit(137))
        assertEquals("exit code 1", WorkloadController.describeExit(1))
    }
}
