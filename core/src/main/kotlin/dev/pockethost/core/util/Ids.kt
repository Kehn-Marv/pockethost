package dev.pockethost.core.util

import kotlin.random.Random

/**
 * Generates opaque, URL-safe, time-ordered identifiers.
 *
 * The first 48 bits are a millisecond timestamp (so ids sort roughly by creation time, which is
 * convenient for logs and list queries) followed by random bits for uniqueness. This is a
 * dependency-free, host-testable stand-in for a ULID.
 */
class IdGenerator(
    private val clock: Clock = Clock.System,
    private val random: Random = Random.Default,
) {
    fun newId(prefix: String): String {
        require(prefix.isNotEmpty() && prefix.all { it.isLetterOrDigit() }) {
            "prefix must be alphanumeric"
        }
        val ts = clock.nowMillis().coerceAtLeast(0)
        val sb = StringBuilder(prefix.length + 1 + 26)
        sb.append(prefix).append('_')
        encodeBase32(ts, 10, sb) // 50 bits of timestamp space
        repeat(16) { sb.append(CROCKFORD[random.nextInt(32)]) }
        return sb.toString()
    }

    private fun encodeBase32(value: Long, chars: Int, out: StringBuilder) {
        var v = value
        val tmp = CharArray(chars)
        for (i in chars - 1 downTo 0) {
            tmp[i] = CROCKFORD[(v and 0x1F).toInt()]
            v = v ushr 5
        }
        out.append(tmp)
    }

    companion object {
        // Crockford base32 alphabet (no I, L, O, U to avoid ambiguity).
        private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    }
}
