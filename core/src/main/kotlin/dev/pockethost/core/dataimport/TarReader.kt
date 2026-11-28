package dev.pockethost.core.dataimport

import java.io.IOException
import java.io.InputStream

/**
 * A streaming reader for tar archives: POSIX ustar, pax extended headers and the GNU long-name
 * extension, which together cover what `tar`, Docker and Python's `tarfile` produce.
 *
 * It only parses. It never touches the filesystem, so deciding which entries are safe to extract
 * is left to [ArchiveExtractor]. Unsupported features (sparse files, multi-volume archives) are
 * rejected with a clear message instead of being extracted wrongly.
 */
class TarReader(input: InputStream) {

    enum class Type { FILE, DIRECTORY, SYMLINK, HARDLINK, SPECIAL }

    class Entry(
        /** The path exactly as stored (after pax or GNU long names are applied), not sanitised. */
        val name: String,
        val type: Type,
        val size: Long,
        val modifiedEpochSeconds: Long?,
        val linkTarget: String?,
    )

    class TarFormatException(message: String) : IOException(message)

    private val input = input
    private var remaining = 0L
    private var padding = 0L
    private var entryCount = 0

    /** Returns the next entry, or null at the end of the archive. */
    fun next(): Entry? {
        skipRest()
        var paxPath: String? = null
        var paxLink: String? = null
        var paxSize: Long? = null
        var paxMtime: Long? = null
        var gnuName: String? = null
        var gnuLink: String? = null
        while (true) {
            val header = readBlock() ?: return null
            if (header.all { it == 0.toByte() }) {
                // End of archive: one or two zero blocks. Anything after them is ignored.
                return null
            }
            verifyChecksum(header)
            val typeFlag = header[156].toInt().toChar()
            val size = parseNumber(header, 124, 12, "size")
            val meta = when (typeFlag) {
                'x', 'g', 'L', 'K' -> readMeta(size)
                else -> null
            }
            when (typeFlag) {
                'x' -> {
                    val records = parsePax(meta!!)
                    records["path"]?.let { paxPath = it }
                    records["linkpath"]?.let { paxLink = it }
                    records["size"]?.toLongOrNull()?.let { paxSize = it }
                    records["mtime"]?.substringBefore('.')?.toLongOrNull()?.let { paxMtime = it }
                    continue
                }
                'g' -> continue // global pax header: nothing PocketHost needs
                'L' -> {
                    gnuName = String(meta!!, Charsets.UTF_8).trimEnd('\u0000')
                    continue
                }
                'K' -> {
                    gnuLink = String(meta!!, Charsets.UTF_8).trimEnd('\u0000')
                    continue
                }
                'S' -> throw TarFormatException("Sparse files are not supported; create the archive without --sparse")
                'M' -> throw TarFormatException("Multi-volume tar archives are not supported")
                'V' -> {
                    skipBytes(size)
                    continue
                }
            }

            val ustar = String(header, 257, 5, Charsets.US_ASCII) == "ustar"
            val rawName = cString(header, 0, 100)
            val prefix = if (ustar) cString(header, 345, 155) else ""
            val name = paxPath ?: gnuName ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
            val dataSize = paxSize ?: size
            val type = when (typeFlag) {
                '0', '\u0000', '7' -> if (name.endsWith("/")) Type.DIRECTORY else Type.FILE
                '5' -> Type.DIRECTORY
                '2' -> Type.SYMLINK
                '1' -> Type.HARDLINK
                else -> Type.SPECIAL // character and block devices, FIFOs, unknown vendor types
            }
            val mtime = paxMtime ?: runCatching { parseNumber(header, 136, 12, "mtime") }.getOrNull()
            val link = paxLink ?: gnuLink ?: cString(header, 157, 100).ifEmpty { null }

            // Only regular files carry data; for everything else, skip whatever the header declares.
            remaining = dataSize
            padding = (512 - dataSize % 512) % 512
            entryCount++
            return Entry(name, type, if (type == Type.FILE) dataSize else 0, mtime, link)
        }
    }

    /** The current entry's data. Reading past the entry returns -1. */
    val data: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n == -1) throw TarFormatException("The archive is truncated (it ends in the middle of a file)")
            remaining -= n
            return n
        }
    }

    private fun skipRest() {
        if (remaining > 0) skipBytes(remaining)
        remaining = 0
        if (padding > 0) skipBytes(padding)
        padding = 0
    }

    private fun skipBytes(count: Long) {
        var left = count
        val buf = ByteArray(8192)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (n == -1) throw TarFormatException("The archive is truncated")
            left -= n
        }
    }

    private fun readBlock(): ByteArray? {
        val block = ByteArray(512)
        var off = 0
        while (off < 512) {
            val n = input.read(block, off, 512 - off)
            if (n == -1) {
                if (off == 0) {
                    if (entryCount == 0) throw TarFormatException("The file is empty or not a tar archive")
                    return null // tolerate archives without the trailing zero blocks
                }
                throw TarFormatException("The archive is truncated")
            }
            off += n
        }
        return block
    }

    private fun readMeta(size: Long): ByteArray {
        if (size < 0 || size > MAX_META_BYTES) throw TarFormatException("An extended header is too large ($size bytes)")
        val bytes = ByteArray(size.toInt())
        var off = 0
        while (off < bytes.size) {
            val n = input.read(bytes, off, bytes.size - off)
            if (n == -1) throw TarFormatException("The archive is truncated")
            off += n
        }
        skipBytes((512 - size % 512) % 512)
        return bytes
    }

    private fun verifyChecksum(header: ByteArray) {
        val stored = runCatching { parseNumber(header, 148, 8, "checksum") }.getOrNull()
            ?: throw TarFormatException("Not a tar archive (unreadable header checksum)")
        var unsigned = 0L
        var signed = 0L
        for (i in header.indices) {
            val b = if (i in 148 until 156) ' '.code.toByte() else header[i]
            unsigned += b.toInt() and 0xFF
            signed += b.toInt()
        }
        if (stored != unsigned && stored != signed) {
            throw TarFormatException("Not a tar archive, or it is damaged (header checksum mismatch at entry ${entryCount + 1})")
        }
    }

    /** Octal (NUL/space terminated) or GNU base-256 binary for large values. */
    private fun parseNumber(header: ByteArray, offset: Int, length: Int, field: String): Long {
        if (header[offset].toInt() and 0x80 != 0) {
            var v = 0L
            for (i in offset + 1 until offset + length) v = (v shl 8) or (header[i].toLong() and 0xFF)
            return v
        }
        val text = String(header, offset, length, Charsets.US_ASCII).trim { it == ' ' || it == '\u0000' }
        if (text.isEmpty()) return 0
        return text.toLongOrNull(8) ?: throw TarFormatException("Invalid $field field in a tar header")
    }

    private fun cString(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && header[end] != 0.toByte()) end++
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    /** pax records: "<length> <key>=<value>\n", where length counts the whole record. */
    private fun parsePax(bytes: ByteArray): Map<String, String> {
        val out = HashMap<String, String>()
        var pos = 0
        while (pos < bytes.size) {
            var space = pos
            while (space < bytes.size && bytes[space] != ' '.code.toByte()) space++
            if (space >= bytes.size) break
            val len = String(bytes, pos, space - pos, Charsets.US_ASCII).toIntOrNull()
                ?: throw TarFormatException("Invalid pax extended header")
            if (len <= 0 || pos + len > bytes.size) throw TarFormatException("Invalid pax extended header")
            val record = String(bytes, space + 1, pos + len - space - 1, Charsets.UTF_8).removeSuffix("\n")
            val eq = record.indexOf('=')
            if (eq > 0) out[record.substring(0, eq)] = record.substring(eq + 1)
            pos += len
        }
        return out
    }

    companion object {
        private const val MAX_META_BYTES = 1L shl 20

        /** True if [block] (the first 512 bytes of a stream) looks like a tar header. */
        fun looksLikeTar(block: ByteArray): Boolean =
            block.size >= 263 && String(block, 257, 5, Charsets.US_ASCII) == "ustar"
    }
}
