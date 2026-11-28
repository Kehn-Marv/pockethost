package dev.pockethost.runtime

import android.content.Context
import android.util.Base64
import android.util.Log
import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate

/**
 * Exports the device's trusted CA certificates to a PEM bundle that OpenSSL (inside the embedded
 * Python) can read.
 *
 * Android stores system CAs under filenames hashed with OpenSSL's legacy subject hash, which current
 * OpenSSL no longer looks up, so pointing SSL_CERT_DIR at the system directory does not work
 * reliably. Reading the `AndroidCAStore` keystore gives exactly the set of certificates the device
 * trusts, including CA updates delivered through the Conscrypt module. User-installed CAs are
 * excluded by default: a CA a user added for traffic inspection should not silently become trusted
 * by every hosted workload.
 */
object CaBundle {
    private const val TAG = "PocketHost/CA"
    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000

    fun ensure(context: Context, includeUserCas: Boolean = false): File? {
        val file = File(context.filesDir, "runtime/ca-bundle.pem")
        if (file.exists() && file.length() > 0 && System.currentTimeMillis() - file.lastModified() < MAX_AGE_MS) {
            return file
        }
        return try {
            val ks = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            val sb = StringBuilder()
            var count = 0
            for (alias in ks.aliases()) {
                if (!includeUserCas && alias.startsWith("user:")) continue
                val cert = ks.getCertificate(alias) as? X509Certificate ?: continue
                sb.append("-----BEGIN CERTIFICATE-----\n")
                sb.append(Base64.encodeToString(cert.encoded, Base64.NO_WRAP).chunked(64).joinToString("\n"))
                sb.append("\n-----END CERTIFICATE-----\n")
                count++
            }
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "ca-bundle.pem.tmp")
            tmp.writeText(sb.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(sb.toString())
                tmp.delete()
            }
            Log.i(TAG, "exported $count trusted CA certificates")
            file
        } catch (t: Throwable) {
            Log.w(TAG, "could not export CA bundle", t)
            file.takeIf { it.exists() }
        }
    }
}
