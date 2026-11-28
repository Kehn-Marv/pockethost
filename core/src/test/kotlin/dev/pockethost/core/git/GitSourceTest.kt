package dev.pockethost.core.git

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitSourceTest {

    private fun ok(url: String, ref: String? = null) = (GitSource.parse(url, ref) as GitSource.Parsed.Ok).spec

    @Test
    fun `github urls in every common form`() {
        for (u in listOf("https://github.com/acme/bot", "https://github.com/acme/bot.git", "github.com/acme/bot", "git@github.com:acme/bot.git")) {
            val s = ok(u)
            assertEquals(GitSource.Host.GITHUB, s.host)
            assertEquals("acme", s.owner)
            assertEquals("bot", s.repo)
            assertNull(s.ref)
        }
        assertEquals("https://api.github.com/repos/acme/bot/zipball", GitSource.archiveUrl(ok("https://github.com/acme/bot")))
    }

    @Test
    fun `github tree url carries the branch`() {
        val s = ok("https://github.com/acme/bot/tree/release/v2")
        assertEquals("release/v2", s.ref)
        assertEquals("https://api.github.com/repos/acme/bot/zipball/release%2Fv2", GitSource.archiveUrl(s))
    }

    @Test
    fun `explicit ref wins`() {
        assertEquals("v1.2.3", ok("https://github.com/acme/bot/tree/main", "v1.2.3").ref)
    }

    @Test
    fun `gitlab nested groups and self managed hosts`() {
        val s = ok("https://gitlab.example.com/group/sub/proj/-/tree/dev")
        assertEquals(GitSource.Host.GITLAB, s.host)
        assertEquals("group/sub", s.owner)
        assertEquals("proj", s.repo)
        assertEquals("dev", s.ref)
        assertEquals("https://gitlab.example.com/api/v4/projects/group%2Fsub%2Fproj/repository/archive.zip?sha=dev", GitSource.archiveUrl(s))
    }

    @Test
    fun `codeberg uses the gitea api with a resolved default branch`() {
        val s = ok("https://codeberg.org/someone/tool")
        assertEquals(GitSource.Host.GITEA, s.host)
        assertEquals("https://codeberg.org/api/v1/repos/someone/tool", GitSource.defaultBranchUrl(s))
        assertEquals("https://codeberg.org/api/v1/repos/someone/tool/archive/main.zip", GitSource.archiveUrl(s, "main"))
    }

    @Test
    fun `bitbucket`() {
        val s = ok("https://bitbucket.org/team/repo/src/develop/")
        assertEquals("develop", s.ref)
        assertEquals("https://bitbucket.org/team/repo/get/develop.zip", GitSource.archiveUrl(s))
    }

    @Test
    fun `plain http and unknown hosts are refused with a reason`() {
        val http = GitSource.parse("http://github.com/a/b")
        assertTrue(http is GitSource.Parsed.Unsupported)
        val unknown = GitSource.parse("https://git.example.org/a/b") as GitSource.Parsed.Unsupported
        assertTrue(unknown.reason.contains("ZIP"))
    }

    @Test
    fun `auth headers follow each host's convention`() {
        assertEquals("Bearer t", GitSource.authHeaders(ok("https://github.com/a/b"), "t")["Authorization"])
        assertEquals("t", GitSource.authHeaders(ok("https://gitlab.com/a/b"), "t")["PRIVATE-TOKEN"])
        assertEquals("token t", GitSource.authHeaders(ok("https://codeberg.org/a/b"), "t")["Authorization"])
        assertTrue(GitSource.authHeaders(ok("https://github.com/a/b"), null).isEmpty())
    }
}
