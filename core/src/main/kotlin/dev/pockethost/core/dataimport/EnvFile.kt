package dev.pockethost.core.dataimport

/**
 * Reads `.env` files: the `KEY=value` format used by docker compose, python-dotenv, Heroku and
 * `fly secrets import`, and suggests which entries should be secrets.
 *
 * Supported: comments (`#`), blank lines, an optional `export ` prefix, spaces around `=`,
 * unquoted values (an inline ` #` starts a comment), single-quoted values (taken literally) and
 * double-quoted values (escapes `\n \r \t \" \\`), both of which may span lines. Variable
 * references such as `${OTHER}` are NOT expanded; the value is kept literally and a note says so.
 * Later duplicates replace earlier ones, with a note.
 */
object EnvFile {

    const val MAX_BYTES = 1 shl 20

    enum class Kind { ENV, SECRET }

    data class Entry(
        val name: String,
        val value: String,
        val line: Int,
        /** What PocketHost suggests; the user confirms or changes it. */
        val suggested: Kind,
        /** Why it is suggested as a secret, for display. */
        val secretReason: String?,
        /** If not null, the entry is not imported by default, for this reason. */
        val skipReason: String?,
        /** If true, the entry can never be imported (PocketHost sets it itself). */
        val blocked: Boolean,
        val notes: List<String>,
    )

    data class Parsed(val entries: List<Entry>, val problems: List<String>)

    private val NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    /** Set by PocketHost for every workload; an imported value would be ignored or break the app. */
    private val BLOCKED_EXACT = setOf("PORT", "PYTHONHOME", "LD_LIBRARY_PATH")
    private val BLOCKED_PREFIXES = listOf("POCKETHOST_", "PORT_")

    /** Describe the old machine, not the phone; importing them usually breaks the app. */
    private val MACHINE_SPECIFIC = setOf("PATH", "HOME", "TMPDIR", "PYTHONPATH", "SSL_CERT_FILE", "REQUESTS_CA_BUNDLE", "PIP_CERT", "VIRTUAL_ENV")

    private val SECRET_WORDS = listOf("TOKEN", "SECRET", "PASSWORD", "PASSWD", "APIKEY", "API_KEY", "PRIVATE", "CREDENTIAL", "DSN")
    private val SECRET_PARTS = setOf("KEY", "PASS", "PWD", "AUTH", "SALT", "COOKIE", "SIGNING", "SIGNATURE", "WEBHOOK")
    private val URL_WITH_PASSWORD = Regex("^[A-Za-z][A-Za-z0-9+.-]*://[^/@\\s:]*:[^/@\\s]+@")

    fun parse(text: String): Parsed {
        val problems = mutableListOf<String>()
        if (text.length > MAX_BYTES) return Parsed(emptyList(), listOf("The file is larger than ${MAX_BYTES / 1024} KB; that is not a .env file"))
        if ('\u0000' in text) return Parsed(emptyList(), listOf("The file contains binary data; that is not a .env file"))
        val src = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val byName = LinkedHashMap<String, Entry>()
        var i = 0
        var lineNo = 1
        fun peek(): Char? = if (i < src.length) src[i] else null

        while (i < src.length) {
            val startLine = lineNo
            val lineEnd = src.indexOf('\n', i).let { if (it == -1) src.length else it }
            val rawLine = src.substring(i, lineEnd)
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                i = lineEnd + 1
                lineNo++
                continue
            }
            var body = trimmed
            if (body.startsWith("export ") || body.startsWith("export\t")) body = body.substring(7).trimStart()
            val eq = body.indexOf('=')
            if (eq <= 0) {
                problems += "Line $startLine: expected NAME=value"
                i = lineEnd + 1
                lineNo++
                continue
            }
            val name = body.substring(0, eq).trim()
            // Continue from just after the first '=' (only whitespace, "export" and the name come
            // before it), scanning the full source so quoted values may continue on later lines.
            i += rawLine.indexOf('=') + 1
            while (peek() == ' ' || peek() == '\t') i++
            val notes = mutableListOf<String>()
            val value: String
            when (peek()) {
                '"', '\'' -> {
                    val quote = src[i]
                    i++
                    val sb = StringBuilder()
                    var closed = false
                    while (i < src.length) {
                        val c = src[i]
                        if (c == '\n') lineNo++
                        if (quote == '"' && c == '\\' && i + 1 < src.length) {
                            when (val n = src[i + 1]) {
                                'n' -> sb.append('\n')
                                'r' -> sb.append('\r')
                                't' -> sb.append('\t')
                                '"' -> sb.append('"')
                                '\\' -> sb.append('\\')
                                else -> sb.append('\\').append(n)
                            }
                            i += 2
                            continue
                        }
                        if (c == quote) {
                            closed = true
                            i++
                            break
                        }
                        sb.append(c)
                        i++
                    }
                    if (!closed) {
                        problems += "Line $startLine: the quoted value of $name is never closed"
                        break
                    }
                    value = sb.toString()
                    // Ignore the rest of the line (normally a comment).
                    val end = src.indexOf('\n', i).let { if (it == -1) src.length else it }
                    val rest = src.substring(i, end).trim()
                    if (rest.isNotEmpty() && !rest.startsWith("#")) problems += "Line $lineNo: ignored text after the closing quote of $name"
                    i = end + 1
                    lineNo++
                }
                else -> {
                    val end = src.indexOf('\n', i).let { if (it == -1) src.length else it }
                    var v = src.substring(i, end)
                    val hash = Regex("\\s#").find(v)
                    if (hash != null) v = v.substring(0, hash.range.first)
                    value = v.trim()
                    i = end + 1
                    lineNo++
                }
            }

            if (!NAME.matches(name)) {
                problems += "Line $startLine: '$name' is not a valid variable name"
                continue
            }
            if ("\${" in value || Regex("\\$[A-Za-z_]").containsMatchIn(value)) {
                notes += "References like \${NAME} are not expanded; the value is imported as written"
            }
            if (byName.containsKey(name)) problems += "Line $startLine: $name appears more than once; the last value is used"

            val upper = name.uppercase()
            val blocked = upper in BLOCKED_EXACT || BLOCKED_PREFIXES.any { upper.startsWith(it) }
            val skip = when {
                blocked -> "PocketHost sets $name itself"
                upper in MACHINE_SPECIFIC -> "$name describes the old machine; PocketHost sets it for the phone"
                else -> null
            }
            val secretReason = secretReason(name, value)
            byName.remove(name)
            byName[name] = Entry(
                name = name, value = value, line = startLine,
                suggested = if (secretReason != null) Kind.SECRET else Kind.ENV,
                secretReason = secretReason, skipReason = skip, blocked = blocked, notes = notes,
            )
        }
        return Parsed(byName.values.toList(), problems)
    }

    /** Why [name]/[value] looks like a credential, or null. */
    fun secretReason(name: String, value: String): String? {
        val upper = name.uppercase()
        SECRET_WORDS.firstOrNull { upper.contains(it) }?.let { return "the name contains $it" }
        upper.split('_').firstOrNull { it in SECRET_PARTS }?.let { return "the name contains $it" }
        if (URL_WITH_PASSWORD.containsMatchIn(value)) return "the value is a URL with a password"
        return null
    }
}
