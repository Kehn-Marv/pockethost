package dev.pockethost.core.supervisor

import dev.pockethost.core.log.LogLevel
import dev.pockethost.core.runtime.OutputLine

/**
 * Assigns a log level to a raw line of process output.
 *
 * Processes do not tag their output, so this is a heuristic. It recognises the common level
 * prefixes produced by Python's `logging`, structured JSON loggers, and uncaught tracebacks.
 * Unrecognised stdout is INFO and unrecognised stderr is WARN, because many runtimes write
 * ordinary diagnostics to stderr.
 */
object LogClassifier {

    private val ERROR_MARKERS = listOf(
        "Traceback (most recent call last)",
        "CRITICAL",
        "FATAL",
        "ERROR",
        "Exception:",
        "Error:",
    )

    private val LEVEL_PREFIX = Regex("""^\s*\[?(DEBUG|INFO|WARN|WARNING|ERROR|CRITICAL|FATAL)\]?[\s:\-|]""", RegexOption.IGNORE_CASE)
    private val JSON_LEVEL = Regex(""""(?:level|severity|levelname)"\s*:\s*"(\w+)"""", RegexOption.IGNORE_CASE)

    /** Lines longer than this are truncated so one runaway line cannot exhaust memory. */
    const val MAX_LINE_CHARS = 8_192

    fun classify(stream: OutputLine.Stream, text: String): LogLevel {
        LEVEL_PREFIX.find(text)?.let { return fromName(it.groupValues[1]) }
        JSON_LEVEL.find(text)?.let { return fromName(it.groupValues[1]) }
        if (stream == OutputLine.Stream.STDERR) {
            return if (ERROR_MARKERS.any { text.contains(it) }) LogLevel.ERROR else LogLevel.WARN
        }
        return LogLevel.INFO
    }

    fun truncate(text: String): String =
        if (text.length <= MAX_LINE_CHARS) text else text.substring(0, MAX_LINE_CHARS) + " …[truncated ${text.length - MAX_LINE_CHARS} chars]"

    private fun fromName(name: String): LogLevel = when (name.uppercase()) {
        "DEBUG", "TRACE" -> LogLevel.DEBUG
        "INFO", "NOTICE" -> LogLevel.INFO
        "WARN", "WARNING" -> LogLevel.WARN
        else -> LogLevel.ERROR
    }
}
