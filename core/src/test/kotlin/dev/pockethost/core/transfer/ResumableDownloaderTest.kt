package dev.pockethost.core.transfer

import com.sun.net.httpserver.HttpServer
import dev.pockethost.core.reliability.FailureCategory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * A local server that supports Range requests and can be told to cut a response short, so real
 * interrupted downloads can be resumed.
 */
class ResumableDownloaderTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var server: HttpServer
    private var content = Random(11).nextBytes(700_000)
    private var etag = "\"v1\""
    /** If > 0, the next full/partial response is cut after this many body bytes. */
    @Volatile private var cutAfter = 0
    private var supportRanges = true
    private val requests = AtomicInteger()
    private val rangeHeaders = java.util.concurrent.CopyOnWriteArrayList<String?>()

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/file") { ex ->
            requests.incrementAndGet()
            val range = ex.requestHeaders.getFirst("Range")
            val ifRange = ex.requestHeaders.getFirst("If-Range")
            rangeHeaders += range
            ex.responseHeaders.add("ETag", etag)
            if (supportRanges) ex.responseHeaders.add("Accept-Ranges", "bytes")
            val start = if (supportRanges && range != null && (ifRange == null || ifRange == etag)) {
                range.removePrefix("bytes=").substringBefore('-').toInt()
            } else 0
            val body = content.copyOfRange(start, content.size)
            if (start > 0) {
                ex.responseHeaders.add("Content-Range", "bytes $start-${content.size - 1}/${content.size}")
                ex.sendResponseHeaders(206, body.size.toLong())
            } else {
                ex.sendResponseHeaders(200, body.size.toLong())
            }
            val out = ex.responseBody
            val limit = cutAfter
            if (limit > 0) {
                cutAfter = 0
                out.write(body, 0, minOf(limit, body.size))
                out.flush()
                ex.close() // abrupt end: client sees a truncated body
                return@createContext
            }
            out.use { it.write(body) }
        }
        server.start()
    }

    @After
    fun tearDown() = server.stop(0)

    private val url get() = "http://127.0.0.1:${server.address.port}/file"
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test
    fun `interrupted download resumes from the partial file`() {
        val dest = tmp.root.resolve("f.bin")
        cutAfter = 250_000
        val d = ResumableDownloader()
        try {
            d.download(url, dest, expectedSha256 = sha(content))
            fail("first attempt should be interrupted")
        } catch (e: ResumableDownloader.DownloadException) {
            assertEquals(FailureCategory.TRANSIENT, e.category)
        }
        assertFalse("nothing is published before completion", dest.exists())
        assertTrue(tmp.root.resolve("f.bin.part").length() > 0)

        val r = d.download(url, dest, expectedSha256 = sha(content))
        assertTrue("second attempt must resume, not restart", r.resumedFrom > 0)
        assertTrue(rangeHeaders.last()!!.startsWith("bytes="))
        assertArrayEquals(content, dest.readBytes())
        assertFalse(tmp.root.resolve("f.bin.part").exists())
    }

    @Test
    fun `changed file on the server restarts instead of splicing two versions`() {
        val dest = tmp.root.resolve("g.bin")
        cutAfter = 100_000
        val d = ResumableDownloader()
        runCatching { d.download(url, dest) }
        // The file changes on the server between attempts.
        content = Random(99).nextBytes(500_000)
        etag = "\"v2\""
        val r = d.download(url, dest, expectedSha256 = sha(content))
        assertEquals(0L, r.resumedFrom)
        assertArrayEquals(content, dest.readBytes())
    }

    @Test
    fun `corrupt download is detected by checksum and deleted`() {
        val dest = tmp.root.resolve("h.bin")
        try {
            ResumableDownloader().download(url, dest, expectedSha256 = "00".repeat(32))
            fail("checksum mismatch must fail")
        } catch (e: ResumableDownloader.DownloadException) {
            assertEquals(FailureCategory.PERMANENT, e.category)
            assertTrue(e.message!!.contains("checksum mismatch"))
        }
        assertFalse(dest.exists())
        assertFalse(tmp.root.resolve("h.bin.part").exists())
    }

    @Test
    fun `server without range support is fetched from the start`() {
        supportRanges = false
        val dest = tmp.root.resolve("i.bin")
        cutAfter = 50_000
        val d = ResumableDownloader()
        runCatching { d.download(url, dest) }
        val r = d.download(url, dest, expectedSha256 = sha(content))
        assertEquals(0L, r.resumedFrom)
        assertArrayEquals(content, dest.readBytes())
    }

    @Test
    fun `size limit is enforced`() {
        val dest = tmp.root.resolve("j.bin")
        try {
            ResumableDownloader().download(url, dest, maxBytes = 1_000)
            fail("must refuse oversized downloads")
        } catch (e: ResumableDownloader.DownloadException) {
            assertEquals(FailureCategory.PERMANENT, e.category)
        }
    }

    private fun redirect(path: String, location: String) = server.createContext(path) { ex ->
        requests.incrementAndGet()
        ex.responseHeaders.add("Location", location)
        ex.sendResponseHeaders(302, -1)
        ex.close()
    }

    @Test
    fun `a strict client refuses a redirect that changes scheme and does not retry it`() {
        val port = server.address.port
        // http to https stands in for https to http: OkHttp treats both as a scheme change.
        redirect("/to-https", "https://127.0.0.1:$port/file?token=secret")
        val dest = tmp.root.resolve("k.bin")
        try {
            ResumableDownloader(ResumableDownloader.strictClient()).download("http://127.0.0.1:$port/to-https", dest)
            fail("a redirect that changes scheme must not be followed")
        } catch (e: ResumableDownloader.DownloadException) {
            assertEquals(FailureCategory.PERMANENT, e.category)
            assertEquals("redirect (HTTP 302) to https://127.0.0.1 was not followed", e.message)
        }
        assertEquals("only the redirect itself was requested", 1, requests.get())
        assertFalse(dest.exists())
    }

    @Test
    fun `a strict client follows a redirect that keeps the scheme`() {
        redirect("/moved", "/file")
        val dest = tmp.root.resolve("l.bin")
        val r = ResumableDownloader(ResumableDownloader.strictClient())
            .download("http://127.0.0.1:${server.address.port}/moved", dest, expectedSha256 = sha(content))
        assertEquals(content.size.toLong(), r.bytes)
        assertArrayEquals(content, dest.readBytes())
    }

    @Test
    fun `a strict client without redirects refuses every redirect`() {
        redirect("/away", "http://example.com/data.zip")
        try {
            ResumableDownloader(ResumableDownloader.strictClient(followRedirects = false))
                .download("http://127.0.0.1:${server.address.port}/away", tmp.root.resolve("m.bin"))
            fail("no redirect may be followed")
        } catch (e: ResumableDownloader.DownloadException) {
            assertEquals(FailureCategory.PERMANENT, e.category)
            assertEquals("redirect (HTTP 302) to http://example.com was not followed", e.message)
        }
    }

    @Test
    fun `stale partial files are cleaned up`() {
        val stale = tmp.root.resolve("old.zip.part").apply { writeText("x"); setLastModified(0) }
        val n = ResumableDownloader().cleanup(tmp.root, maxAgeMillis = 1_000)
        assertEquals(1, n)
        assertFalse(stale.exists())
    }
}
