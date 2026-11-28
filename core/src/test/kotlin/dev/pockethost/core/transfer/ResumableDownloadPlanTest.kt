package dev.pockethost.core.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResumableDownloadPlanTest {

    @Test
    fun `fresh download sends no range`() {
        val req = ResumableDownloadPlan.nextRequest(DownloadState(url = "u"))
        assertFalse(req.headers.containsKey("Range"))
    }

    @Test
    fun `partial download sends range and if-range`() {
        val req = ResumableDownloadPlan.nextRequest(
            DownloadState(url = "u", bytesDownloaded = 1024, validator = "\"etag-1\""),
        )
        assertEquals("bytes=1024-", req.headers["Range"])
        assertEquals("\"etag-1\"", req.headers["If-Range"])
    }

    @Test
    fun `206 means append`() {
        val s = DownloadState(url = "u", bytesDownloaded = 1024)
        assertEquals(ResumeDecision.AppendFromOffset, ResumableDownloadPlan.interpret(s, 206, "bytes"))
    }

    @Test
    fun `200 after partial means overwrite from start`() {
        val s = DownloadState(url = "u", bytesDownloaded = 1024)
        assertEquals(ResumeDecision.OverwriteFromStart, ResumableDownloadPlan.interpret(s, 200, null))
    }

    @Test
    fun `416 with complete data means already complete`() {
        val s = DownloadState(url = "u", bytesDownloaded = 2048, totalBytes = 2048)
        assertEquals(ResumeDecision.AlreadyComplete, ResumableDownloadPlan.interpret(s, 416, "bytes"))
    }

    @Test
    fun `416 with incomplete data forces restart`() {
        val s = DownloadState(url = "u", bytesDownloaded = 500, totalBytes = 2048)
        assertTrue(ResumableDownloadPlan.interpret(s, 416, "bytes") is ResumeDecision.Restart)
    }

    @Test
    fun `5xx is a retryable failure`() {
        val s = DownloadState(url = "u")
        assertEquals(ResumeDecision.Failed(503), ResumableDownloadPlan.interpret(s, 503, null))
    }

    @Test
    fun `checksum verification`() {
        assertTrue(ResumableDownloadPlan.checksumMatches(null, "anything"))
        assertTrue(ResumableDownloadPlan.checksumMatches("ABCDEF", "abcdef"))
        assertFalse(ResumableDownloadPlan.checksumMatches("abc123", "def456"))
    }

    @Test
    fun `completion flag reflects totals`() {
        assertTrue(DownloadState("u", bytesDownloaded = 10, totalBytes = 10).isComplete)
        assertFalse(DownloadState("u", bytesDownloaded = 9, totalBytes = 10).isComplete)
        assertFalse(DownloadState("u", bytesDownloaded = 9, totalBytes = null).isComplete)
    }
}
