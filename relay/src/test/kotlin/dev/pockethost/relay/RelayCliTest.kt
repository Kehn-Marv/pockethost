package dev.pockethost.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayCliTest {

    @Test
    fun `serve options must be known, valued and unique`() {
        assertThrows(UsageException::class.java) { parseServeOptions(listOf("--devices", "d.txt", "--bogus", "x")) }
        assertThrows(UsageException::class.java) { parseServeOptions(listOf("--devices")) }
        assertThrows(UsageException::class.java) { parseServeOptions(listOf("--port", "1", "--port", "2")) }
        assertThrows(UsageException::class.java) { parseServeOptions(listOf("--port", "0")) }
        assertThrows(UsageException::class.java) { parseServeOptions(listOf("--trust-forwarded-for", "yes")) }
        assertThrows(UsageException::class.java) { parseServeOptions(listOf("--public-base", "relay.example.com")) }
        val ok = parseServeOptions(listOf("--devices", "d.txt", "--port", "8443", "--trust-forwarded-for", "true"))
        assertEquals("8443", ok["--port"])
        assertEquals("true", ok["--trust-forwarded-for"])
    }

    @Test
    fun `devices file rejects bad ids, bad hashes and duplicates`() {
        val hash = "a".repeat(64)
        assertEquals(mapOf("phone-1" to hash), parseDevices(listOf("# comment", "", "  phone-1   $hash  ")))
        for (bad in listOf("Phone_1 $hash", "a--b $hash", "-phone $hash", "phone ABC", "phone", "x".repeat(33) + " $hash")) {
            assertThrows("should reject: $bad", UsageException::class.java) { parseDevices(listOf(bad)) }
        }
        val dup = assertThrows(UsageException::class.java) { parseDevices(listOf("phone $hash", "phone $hash")) }
        assertTrue(dup.message!!.contains("twice"))
    }
}
