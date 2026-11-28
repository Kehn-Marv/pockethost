package dev.pockethost.runtime

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Prepares the embedded CPython runtime on device.
 *
 * The interpreter's shared objects ship in jniLibs and are extracted by the installer into
 * nativeLibraryDir (an execute-permitted, app-read-only location). The standard library ships as a
 * zip asset and is extracted here, once, into app-private storage. The extraction is verified
 * against the SHA-256 recorded at build time and guarded by a marker file so it is skipped on
 * subsequent launches.
 */
class PythonInstallation(private val context: Context) {

    @Serializable
    private data class RuntimeManifest(
        val pythonVersion: String,
        val pythonMinor: String,
        val home: String,
        val abis: List<AbiEntry>,
    )

    @Serializable
    private data class AbiEntry(
        val abi: String,
        val triple: String,
        val asset: String,
        val assetSha256: String,
        val libs: List<String>,
    )

    data class Prepared(
        val version: String,
        val minor: String,
        val triple: String,
        val abi: String,
        /** PYTHONHOME: the directory whose `lib/python<minor>` holds the stdlib and lib-dynload. */
        val home: File,
        /** Directory that native libs were extracted to by the installer. */
        val nativeLibraryDir: String,
        /** Absolute path of the launcher executable (libpocketpython.so). */
        val launcherPath: String,
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun isSupportedOnThisDevice(): Boolean = selectAbiEntry() != null

    fun supportedAbi(): String? = selectAbiEntry()?.abi

    /** Extract (if needed) and return the prepared installation. Safe to call repeatedly. */
    @Synchronized
    fun ensurePrepared(): Prepared {
        val manifest = readManifest()
        val entry = selectAbiEntry(manifest)
            ?: error("No embedded Python for this device's ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")

        val root = File(context.filesDir, "runtimes/${manifest.home}/${entry.abi}")
        val marker = File(root, ".staged")
        val launcher = File(context.applicationInfo.nativeLibraryDir, LAUNCHER_LIB)

        if (!launcher.exists()) {
            error("launcher $LAUNCHER_LIB missing from nativeLibraryDir; was the ABI built?")
        }

        if (!(marker.exists() && marker.readText().trim() == entry.assetSha256)) {
            extract(entry, root, marker)
        }

        return Prepared(
            version = manifest.pythonVersion,
            minor = manifest.pythonMinor,
            triple = entry.triple,
            abi = entry.abi,
            home = root,
            nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
            launcherPath = launcher.absolutePath,
        )
    }

    private fun extract(entry: AbiEntry, root: File, marker: File) {
        Log.i(TAG, "extracting ${entry.asset} -> $root")
        // Verify the asset bytes before trusting them.
        val assetSha = context.assets.open("python/${entry.asset}").use { sha256(it) }
        if (assetSha != entry.assetSha256) {
            error("Python asset ${entry.asset} failed integrity check (expected ${entry.assetSha256}, got $assetSha)")
        }

        // Extract into a temp dir then swap, so a crash mid-extract never leaves a half runtime.
        val tmp = File(root.parentFile, "${root.name}.tmp")
        if (tmp.exists()) tmp.deleteRecursively()
        tmp.mkdirs()

        context.assets.open("python/${entry.asset}").use { raw ->
            ZipInputStream(raw.buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    val outFile = File(tmp, e.name)
                    // Guard against zip path traversal.
                    if (!outFile.canonicalPath.startsWith(tmp.canonicalPath + File.separator)) {
                        error("illegal zip entry ${e.name}")
                    }
                    if (e.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        outFile.outputStream().buffered().use { zip.copyTo(it) }
                    }
                    zip.closeEntry()
                }
            }
        }

        if (root.exists()) root.deleteRecursively()
        if (!tmp.renameTo(root)) {
            // Fallback for cross-link rename failure.
            tmp.copyRecursively(root, overwrite = true)
            tmp.deleteRecursively()
        }
        marker.writeText(entry.assetSha256)
        Log.i(TAG, "extraction complete")
    }

    private fun readManifest(): RuntimeManifest =
        context.assets.open("python/runtime.json").use {
            json.decodeFromString(RuntimeManifest.serializer(), it.readBytes().decodeToString())
        }

    private fun selectAbiEntry(manifest: RuntimeManifest = readManifest()): AbiEntry? {
        for (abi in Build.SUPPORTED_ABIS) {
            manifest.abis.firstOrNull { it.abi == abi }?.let { return it }
        }
        return null
    }

    private fun sha256(input: java.io.InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) {
            val r = input.read(buf)
            if (r == -1) break
            md.update(buf, 0, r)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "PocketHost/Python"
        const val LAUNCHER_LIB = "libpocketpython.so"
    }
}
