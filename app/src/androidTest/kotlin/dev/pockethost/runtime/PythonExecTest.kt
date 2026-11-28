package dev.pockethost.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.pockethost.core.runtime.OutputLine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Proves that the embedded CPython runtime actually executes as a real child process on the device:
 * output capture, extension-module loading from extracted storage, and a working local HTTP server.
 *
 * These run on a connected device/emulator of a staged ABI.
 */
@RunWith(AndroidJUnit4::class)
class PythonExecTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val backend = NativeProcessBackend(scope)
    private val provider = PythonRuntimeProvider(context, backend)

    private fun workDir(name: String): File =
        File(context.cacheDir, "pytest/$name").apply { mkdirs() }

    private data class Run(val code: Int, val stdout: List<String>, val stderr: List<String>)

    private fun runPython(args: List<String>, dir: File, timeoutMs: Long = 60_000): Run = runBlocking {
        val spec = provider.adHocSpec(args, dir)
        val handle = backend.launch(spec)
        val lines = CopyOnWriteArrayList<OutputLine>()
        val collector = launch { handle.output.collect { lines += it } }
        val code = withTimeout(timeoutMs) { handle.awaitExit() }
        collector.join()
        Run(
            code = code,
            stdout = lines.filter { it.stream == OutputLine.Stream.STDOUT }.map { it.text },
            stderr = lines.filter { it.stream == OutputLine.Stream.STDERR }.map { it.text },
        )
    }

    @Test
    fun prints_and_reports_version() {
        val r = runPython(
            listOf("-c", "import sys; print('hello from pockethost'); print(sys.version.split()[0])"),
            workDir("print"),
        )
        assertEquals("stderr: ${r.stderr}", 0, r.code)
        assertTrue(r.stdout.any { it == "hello from pockethost" })
        assertTrue(r.stdout.any { it.startsWith("3.14") })
    }

    @Test
    fun loads_native_extension_modules() {
        // This is the real test of extension-module loading (lib-dynload) from extracted storage
        // with their NEEDED interpreter libraries resolved from nativeLibraryDir.
        val r = runPython(
            listOf(
                "-c",
                "import ssl, sqlite3, hashlib, json, zlib, lzma, ctypes; " +
                    "print('ssl', ssl.OPENSSL_VERSION.split()[1]); " +
                    "print('sqlite', sqlite3.sqlite_version); " +
                    "print('digest', hashlib.sha256(b'x').hexdigest()[:8]); " +
                    "print('ok')",
            ),
            workDir("mods"),
        )
        assertEquals("stderr: ${r.stderr}", 0, r.code)
        assertTrue("expected ok, got ${r.stdout}", r.stdout.contains("ok"))
        assertTrue(r.stdout.any { it.startsWith("ssl ") })
        assertTrue(r.stdout.any { it.startsWith("sqlite ") })
    }

    @Test
    fun can_write_and_read_project_files() {
        val dir = workDir("files")
        val r = runPython(
            listOf(
                "-c",
                "open('data.txt','w').write('persist'); print(open('data.txt').read())",
            ),
            dir,
        )
        assertEquals(0, r.code)
        assertTrue(r.stdout.contains("persist"))
        assertTrue(File(dir, "data.txt").exists())
    }

    @Test
    fun serves_a_local_http_request() = runBlocking<Unit> {
        val port = 18731
        val script = """
            import http.server, socketserver
            class H(http.server.BaseHTTPRequestHandler):
                def do_GET(self):
                    self.send_response(200)
                    self.send_header('Content-Type', 'text/plain')
                    self.end_headers()
                    self.wfile.write(b'pockethost-ok')
                def log_message(self, *a):
                    pass
            with socketserver.TCPServer(('127.0.0.1', $port), H) as s:
                print('listening', flush=True)
                s.handle_request()
        """.trimIndent()

        val spec = provider.adHocSpec(listOf("-c", script), workDir("http"))
        val handle = backend.launch(spec)
        val lines = CopyOnWriteArrayList<OutputLine>()
        val collector = launch { handle.output.collect { lines += it } }
        try {
            withTimeout(30_000) {
                while (lines.none { it.text.contains("listening") }) {
                    kotlinx.coroutines.delay(100)
                }
            }
            val body = withContextIO {
                val conn = URL("http://127.0.0.1:$port/").openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.inputStream.bufferedReader().use { it.readText() }
            }
            assertEquals("pockethost-ok", body)
            withTimeout(10_000) { handle.awaitExit() }
        } finally {
            handle.terminate(2_000)
            collector.join()
        }
    }

    private suspend fun <T> withContextIO(block: () -> T): T =
        kotlinx.coroutines.withContext(Dispatchers.IO) { block() }
}
