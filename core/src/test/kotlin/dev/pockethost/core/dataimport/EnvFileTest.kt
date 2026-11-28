package dev.pockethost.core.dataimport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvFileTest {

    private fun parse(text: String) = EnvFile.parse(text)
    private fun EnvFile.Parsed.value(name: String) = entries.single { it.name == name }.value

    @Test
    fun `parses the common dotenv forms`() {
        val p = parse(
            """
            # comment
            export APP_ENV=production
            PLAIN = hello world   # trailing comment
            EMPTY=
            SINGLE='no ${'$'}expansion \n here'
            DOUBLE="tab\there\nnext line \"quoted\""
            HASH_IN_VALUE=abc#def
            """.trimIndent(),
        )
        assertEquals(listOf<String>(), p.problems)
        assertEquals("production", p.value("APP_ENV"))
        assertEquals("hello world", p.value("PLAIN"))
        assertEquals("", p.value("EMPTY"))
        assertEquals("no \$expansion \\n here", p.value("SINGLE"))
        assertEquals("tab\there\nnext line \"quoted\"", p.value("DOUBLE"))
        assertEquals("abc#def", p.value("HASH_IN_VALUE"))
    }

    @Test
    fun `quoted values may span lines`() {
        val p = parse("KEY=\"line one\nline two\"\nAFTER=1\nPEM='-----BEGIN-----\nabc\n-----END-----'\n")
        assertEquals("line one\nline two", p.value("KEY"))
        assertEquals("1", p.value("AFTER"))
        assertEquals("-----BEGIN-----\nabc\n-----END-----", p.value("PEM"))
        assertEquals(3, p.entries.single { it.name == "AFTER" }.line)
    }

    @Test
    fun `windows line endings and a byte order mark are handled`() {
        val p = parse("\uFEFFA=1\r\nB=2\r\n")
        assertEquals(listOf("A", "B"), p.entries.map { it.name })
        assertEquals("1", p.value("A"))
    }

    @Test
    fun `bad lines, bad names, duplicates and unclosed quotes are reported`() {
        val p = parse("NOEQUALS\n1BAD=x\nDUP=a\nDUP=b\nOPEN=\"never closed\n")
        assertTrue(p.problems.any { it.contains("expected NAME=value") })
        assertTrue(p.problems.any { it.contains("'1BAD' is not a valid") })
        assertTrue(p.problems.any { it.contains("DUP appears more than once") })
        assertTrue(p.problems.any { it.contains("never closed") })
        assertEquals("b", p.value("DUP"))
        assertFalse(p.entries.any { it.name == "OPEN" })
    }

    @Test
    fun `secrets are suggested by name and by passwords in URLs`() {
        val p = parse(
            "API_TOKEN=x\nSTRIPE_KEY=x\nDB_PASSWORD=x\nSENTRY_DSN=x\nDATABASE_URL=postgres://app:s3cret@db.example.com/app\n" +
                "REDIS_URL=redis://cache:6379/0\nLOG_LEVEL=info\nKEYBOARD_LAYOUT=us\n",
        )
        val secret = p.entries.filter { it.suggested == EnvFile.Kind.SECRET }.map { it.name }
        assertEquals(listOf("API_TOKEN", "STRIPE_KEY", "DB_PASSWORD", "SENTRY_DSN", "DATABASE_URL"), secret)
        assertEquals("the value is a URL with a password", p.entries.single { it.name == "DATABASE_URL" }.secretReason)
        assertNull(p.entries.single { it.name == "KEYBOARD_LAYOUT" }.secretReason)
    }

    @Test
    fun `variables PocketHost sets are blocked and machine paths are off by default`() {
        val p = parse("PORT=8000\nPORT_ADMIN=9000\nPOCKETHOST_DATA_DIR=/x\nPATH=/usr/bin\nHOME=/home/me\nAPP=1\n")
        fun e(n: String) = p.entries.single { it.name == n }
        assertTrue(e("PORT").blocked)
        assertTrue(e("PORT_ADMIN").blocked)
        assertTrue(e("POCKETHOST_DATA_DIR").blocked)
        assertFalse(e("PATH").blocked)
        assertTrue(e("PATH").skipReason!!.contains("old machine"))
        assertNull(e("APP").skipReason)
    }

    @Test
    fun `references are kept literally with a note`() {
        val p = parse("BASE=/srv\nFULL=\${BASE}/app\n")
        assertEquals("\${BASE}/app", p.value("FULL"))
        assertTrue(p.entries.single { it.name == "FULL" }.notes.single().contains("not expanded"))
    }

    @Test
    fun `binary input is refused`() {
        assertTrue(parse("A=1\u0000\u0001").problems.single().contains("binary"))
    }
}
