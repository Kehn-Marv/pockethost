package dev.pockethost.relay

import java.io.File
import java.io.FileInputStream
import java.net.InetAddress
import java.security.KeyStore
import java.security.SecureRandom
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlin.system.exitProcess

/**
 * Command line for the reference relay.
 *
 * ```
 * pockethost-relay new-device <device-id>          # prints a token (give to the phone) and the hash line
 * pockethost-relay serve --devices devices.txt --public-base https://relay.example.com [options]
 * ```
 *
 * devices.txt holds one `<device-id> <sha256-of-token>` per line, so the file never contains a
 * usable credential. Run behind a TLS-terminating proxy (Caddy, nginx) or pass a PKCS#12 keystore.
 */
fun main(args: Array<String>) {
    try {
        when (args.firstOrNull()) {
            "new-device" -> newDevice(args.drop(1))
            "serve" -> serve(args.drop(1))
            else -> throw UsageException(null)
        }
    } catch (e: UsageException) {
        e.message?.let { System.err.println("error: $it") }
        System.err.println(USAGE)
        exitProcess(2)
    }
}

/** A command-line mistake: reported with the usage text and exit status 2, never a stack trace. */
internal class UsageException(message: String?) : Exception(message)

internal val SERVE_OPTIONS = setOf(
    "--devices", "--public-base", "--bind", "--port", "--host-suffix",
    "--trust-forwarded-for", "--tls-keystore", "--tls-password-env",
)

/** Parses `--flag value` pairs. Unknown, repeated or value-less flags are errors. */
internal fun parseServeOptions(args: List<String>): Map<String, String> {
    val opts = LinkedHashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val flag = args[i]
        if (flag !in SERVE_OPTIONS) throw UsageException("unknown option '$flag'")
        val value = args.getOrNull(i + 1) ?: throw UsageException("$flag needs a value")
        if (opts.put(flag, value) != null) throw UsageException("$flag was given more than once")
        i += 2
    }
    opts["--trust-forwarded-for"]?.let {
        if (it != "true" && it != "false") throw UsageException("--trust-forwarded-for must be 'true' or 'false'")
    }
    opts["--port"]?.let {
        if (it.toIntOrNull() !in 1..65535) throw UsageException("--port must be a number from 1 to 65535")
    }
    opts["--public-base"]?.let {
        if (!it.startsWith("https://") && !it.startsWith("http://")) throw UsageException("--public-base must start with https:// or http://")
    }
    return opts
}

/** Parses the devices file: `<device-id> <sha256-hex>` per line, `#` comments allowed. */
internal fun parseDevices(lines: List<String>): Map<String, String> {
    val devices = LinkedHashMap<String, String>()
    lines.forEachIndexed { index, raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
        val parts = line.split(Regex("\\s+"))
        val where = "devices file line ${index + 1}"
        if (parts.size != 2) throw UsageException("$where: expected '<device-id> <sha256-of-token>'")
        val (id, hash) = parts
        if (!Relay.DEVICE_ID.matches(id)) throw UsageException("$where: invalid device id '$id' ($DEVICE_ID_RULE)")
        if (!Regex("^[0-9a-f]{64}$").matches(hash)) throw UsageException("$where: the hash must be 64 lowercase hex characters")
        if (devices.put(id, hash) != null) throw UsageException("$where: device '$id' is listed twice")
    }
    return devices
}

private const val DEVICE_ID_RULE = "1-32 lowercase letters or digits, single hyphens between them"

private fun newDevice(args: List<String>) {
    val id = args.singleOrNull() ?: throw UsageException("new-device takes exactly one device id")
    if (!Relay.DEVICE_ID.matches(id)) throw UsageException("invalid device id '$id' ($DEVICE_ID_RULE)")
    val token = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    println("Device token (enter this in PocketHost, then discard it):")
    println("  $token")
    println("Add this line to your devices file:")
    println("  $id ${Relay.sha256(token)}")
}

private fun serve(args: List<String>) {
    val opts = parseServeOptions(args)
    val devicesFile = opts["--devices"] ?: throw UsageException("--devices is required")
    val publicBase = opts["--public-base"] ?: throw UsageException("--public-base is required")
    val file = File(devicesFile)
    if (!file.isFile) throw UsageException("devices file '$devicesFile' does not exist")
    val devices = parseDevices(file.readLines())
    val bind = InetAddress.getByName(opts["--bind"] ?: "127.0.0.1")
    val port = (opts["--port"] ?: "8080").toInt()

    val factory = opts["--tls-keystore"]?.let { path ->
        val envName = opts["--tls-password-env"] ?: "RELAY_TLS_PASSWORD"
        val password = (System.getenv(envName) ?: throw UsageException("environment variable $envName (keystore password) is not set")).toCharArray()
        val ks = KeyStore.getInstance("PKCS12").apply { FileInputStream(path).use { load(it, password) } }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, password) }
        SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }.serverSocketFactory
    }

    val relay = Relay(
        RelayConfig(
            bindAddress = bind,
            port = port,
            devices = devices,
            publicBase = publicBase,
            hostSuffix = opts["--host-suffix"],
            trustForwardedFor = opts["--trust-forwarded-for"] == "true",
            socketFactory = factory ?: javax.net.ServerSocketFactory.getDefault(),
        ),
    ).start()
    Runtime.getRuntime().addShutdownHook(Thread { relay.close() })
    println("PocketHost relay on ${bind.hostAddress}:${relay.boundPort} with ${devices.size} device(s)")
    Thread.currentThread().join()
}

private const val USAGE = """usage:
  pockethost-relay new-device <device-id>
  pockethost-relay serve --devices <file> --public-base <url> [--bind 127.0.0.1] [--port 8080]
                         [--host-suffix relay.example.com] [--trust-forwarded-for true|false]
                         [--tls-keystore relay.p12 --tls-password-env RELAY_TLS_PASSWORD]"""
