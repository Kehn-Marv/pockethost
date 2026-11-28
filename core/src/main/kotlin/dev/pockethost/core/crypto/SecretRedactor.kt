package dev.pockethost.core.crypto

/**
 * Removes secret values from text before it is written to a log, a crash report, or a diagnostics
 * export.
 *
 * This is defence in depth, not the primary control: the primary control is never passing secrets
 * to the logger. But runtime stdout/stderr is attacker-influenced and may echo an environment
 * variable, so every log line from a workload is passed through a redactor seeded with that
 * project's secret values.
 *
 * Only values at or above [minLength] are matched, so short, low-entropy secrets do not cause the
 * redactor to blank out ordinary words. Register meaningful secrets (tokens, keys) accordingly.
 */
class SecretRedactor(
    secretValues: Collection<String>,
    private val minLength: Int = 6,
    private val mask: String = "\u2588\u2588\u2588REDACTED\u2588\u2588\u2588",
) {
    // Longest first so overlapping secrets redact the longer match.
    private val needles: List<String> =
        secretValues.filter { it.length >= minLength }.distinct().sortedByDescending { it.length }

    fun redact(text: String): String {
        if (needles.isEmpty() || text.isEmpty()) return text
        var result = text
        for (needle in needles) {
            if (needle.isEmpty()) continue
            result = result.replace(needle, mask)
        }
        return result
    }

    fun hasSecrets(): Boolean = needles.isNotEmpty()

    companion object {
        /** A redactor that masks nothing, for projects with no secrets. */
        val EMPTY = SecretRedactor(emptyList())
    }
}
