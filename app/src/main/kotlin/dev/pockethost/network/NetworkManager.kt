package dev.pockethost.network

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dev.pockethost.core.gateway.ClientGuard
import dev.pockethost.core.gateway.GatewayHandler
import dev.pockethost.core.gateway.GatewayServer
import dev.pockethost.core.gateway.TokenAuthenticator
import dev.pockethost.core.gateway.Upstream
import dev.pockethost.core.lifecycle.WorkloadState
import dev.pockethost.core.tunnel.ProbeRegistry
import dev.pockethost.core.tunnel.TunnelClient
import dev.pockethost.data.Exposure
import dev.pockethost.data.Project
import dev.pockethost.data.Store
import dev.pockethost.deploy.DeploymentManager
import dev.pockethost.observability.EventLog
import dev.pockethost.security.SecretStore
import dev.pockethost.security.SystemSecrets
import dev.pockethost.supervisor.Supervisor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Calendar
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import javax.security.auth.x500.X500Principal

/**
 * Network exposure for hosted services.
 *
 * - LOCAL (default): loopback only; nothing is listening on any other interface.
 * - LAN: an authenticated HTTPS gateway bound to the Wi-Fi address and, if a VPN such as Tailscale
 *   or WireGuard is up, to its address too (private-network access).
 * - PUBLIC: the service is announced to the user's relay over an outbound tunnel. The relay only
 *   forwards bytes; authentication still happens here on the phone.
 *
 * Every non-local exposure requires the per-project access token. There is no token-free mode.
 *
 * Listeners and the tunnel exist only while Hosting Mode is active ([start] to [stop]); [apply]
 * does nothing outside that window.
 */
class NetworkManager(
    private val store: Store,
    private val secrets: SecretStore,
    private val system: SystemSecrets,
    private val deployments: DeploymentManager,
    private val supervisor: Supervisor,
    private val connectivity: ConnectivityMonitor,
    private val events: EventLog,
    private val scope: CoroutineScope,
) {
    data class LanEndpoint(val projectId: String, val address: String, val port: Int, val url: String)

    data class ServiceState(
        val projectId: String,
        val exposure: Exposure,
        val lan: List<LanEndpoint> = emptyList(),
        val lanError: String? = null,
        val publicUrl: String? = null,
        val publicVerified: Boolean = false,
    )

    private class Bound(val addresses: List<String>, val port: Int, val servers: List<GatewayServer>)

    private val handlers = ConcurrentHashMap<String, GatewayHandler>()
    private val servers = ConcurrentHashMap<String, Bound>()
    private val probes = ProbeRegistry()
    private val guard = ClientGuard()
    private val _services = MutableStateFlow<Map<String, ServiceState>>(emptyMap())
    val services: StateFlow<Map<String, ServiceState>> = _services.asStateFlow()

    @Volatile private var tunnel: TunnelClient? = null
    /** Relay URL and device token the current [tunnel] was built with. */
    @Volatile private var tunnelConfig: Pair<String, String>? = null
    private var tunnelStatusJob: Job? = null
    /** Services announced to the relay; read by the tunnel on every (re)connect. */
    @Volatile private var publicHandlers: Map<String, GatewayHandler> = emptyMap()
    private val _tunnelStatus = MutableStateFlow(TunnelClient.Status())
    val tunnelStatus: StateFlow<TunnelClient.Status> = _tunnelStatus.asStateFlow()

    private val generation = connectivity.state.map { it.generation }
        .stateIn(scope, kotlinx.coroutines.flow.SharingStarted.Eagerly, connectivity.state.value.generation)

    @Volatile private var active = false
    private var addressWatchJob: Job? = null

    // region tokens

    /** The access token clients must present. Created on first use, stored as a reserved secret. */
    fun accessToken(projectId: String): String =
        secrets.revealOne(projectId, SecretStore.GATEWAY_TOKEN) ?: newToken().also { secrets.put(projectId, SecretStore.GATEWAY_TOKEN, it) }

    fun rotateToken(projectId: String): String {
        val t = newToken()
        secrets.put(projectId, SecretStore.GATEWAY_TOKEN, t)
        // Every LAN listener and tunnel stream for this project shares one handler, so replacing
        // its token revokes the old one everywhere at once, including on open listeners.
        handlers[projectId]?.auth?.replace(t)
        events.info(projectId, "token_rotated", "Access token rotated; old links stop working")
        return t
    }

    private fun newToken(): String = ByteArray(24).also { SecureRandom().nextBytes(it) }
        .let { Base64.encodeToString(it, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) }

    // endregion

    // region relay settings

    var relayUrl: String?
        get() = store.setting(KEY_RELAY_URL)?.takeIf { it.isNotBlank() }
        set(v) = store.putSetting(KEY_RELAY_URL, v?.trim().orEmpty())

    fun setRelayToken(token: String?) = system.put(SystemSecrets.RELAY_TOKEN, token?.trim()?.takeIf { it.isNotEmpty() })
    fun hasRelayToken(): Boolean = system.has(SystemSecrets.RELAY_TOKEN)

    /**
     * Returns a problem with [url], or null if it is usable: `wss://host[:port]/…/v1/tunnel`, or
     * plain `ws://` only to this device's loopback (for a relay running on the phone itself).
     */
    fun validateRelayUrl(url: String): String? {
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return "That is not a valid URL"
        val host = uri.host
        return when {
            uri.scheme == null || host.isNullOrEmpty() -> "Enter a full URL such as wss://relay.example.com/v1/tunnel"
            uri.rawUserInfo != null -> "The URL must not contain a user name or password"
            uri.scheme == "ws" && host != "127.0.0.1" && host != "localhost" -> "Use a wss:// URL (TLS is required for the relay)"
            uri.scheme != "wss" && uri.scheme != "ws" -> "Use a wss:// URL (TLS is required for the relay)"
            !(uri.rawPath ?: "").endsWith("/v1/tunnel") -> "The URL should end in /v1/tunnel"
            uri.rawQuery != null || uri.rawFragment != null -> "The URL must not have a query or fragment"
            else -> null
        }
    }

    // endregion

    /** Starts exposure according to each project's setting. Called when hosting starts. */
    @Synchronized
    fun start() {
        active = true
        apply()
        addressWatchJob?.cancel()
        addressWatchJob = scope.launch {
            // Rebind LAN listeners when the Wi-Fi or VPN address changes.
            connectivity.state.map { it.lanAddress to it.vpnAddress }.distinctUntilChanged().collect { if (active) apply() }
        }
    }

    @Synchronized
    fun stop() {
        active = false
        addressWatchJob?.cancel()
        addressWatchJob = null
        servers.values.flatMap { it.servers }.forEach { runCatching { it.close() } }
        servers.clear()
        stopTunnel()
        _services.value = emptyMap()
    }

    private fun stopTunnel() {
        tunnelStatusJob?.cancel()
        tunnelStatusJob = null
        tunnel?.stop()
        tunnel = null
        tunnelConfig = null
        _tunnelStatus.value = TunnelClient.Status()
    }

    fun setExposure(projectId: String, exposure: Exposure) {
        val p = store.project(projectId) ?: return
        store.updateProject(p.copy(exposure = exposure, gatewayPort = p.gatewayPort ?: nextGatewayPort(), updatedAt = System.currentTimeMillis()))
        if (exposure != Exposure.LOCAL) accessToken(projectId)
        events.info(projectId, "exposure", "Exposure set to ${exposure.name.lowercase()}")
        if (active) apply()
    }

    /**
     * Reconciles listeners and the tunnel with the current settings. Does nothing while Hosting
     * Mode is off, so settings changes made then never open a listener.
     */
    @Synchronized
    fun apply() {
        if (!active) return
        val projects = store.projects()
        val net = connectivity.state.value
        val states = HashMap<String, ServiceState>()

        // LAN listeners.
        val wantLan = projects.filter { it.exposure == Exposure.LAN && it.activeDeploymentId != null }
        for (id in servers.keys.toList()) {
            if (wantLan.none { it.id == id }) servers.remove(id)?.servers?.forEach { runCatching { it.close() } }
        }
        for (p in wantLan) {
            // Bind only to specific interfaces (Wi-Fi, VPN), never to all interfaces.
            val addresses = listOfNotNull(net.lanAddress, net.vpnAddress).distinct()
            val port = p.gatewayPort ?: nextGatewayPort().also { store.updateProject(p.copy(gatewayPort = it)) }
            val current = servers[p.id]
            if (current != null && current.addresses == addresses && current.port == port && current.servers.all { it.isRunning }) {
                states[p.id] = ServiceState(p.id, p.exposure, lan = addresses.map { LanEndpoint(p.id, it, port, "https://$it:$port/") })
                continue
            }
            current?.servers?.forEach { runCatching { it.close() } }
            servers.remove(p.id)
            if (addresses.isEmpty()) {
                states[p.id] = ServiceState(p.id, p.exposure, lanError = "Not connected to Wi-Fi or a VPN")
                continue
            }
            val started = mutableListOf<GatewayServer>()
            try {
                val factory = tlsFactory()
                for (addr in addresses) {
                    started += GatewayServer(InetAddress.getByName(addr), port, handler(p), socketFactory = factory).start()
                }
                servers[p.id] = Bound(addresses, port, started)
                states[p.id] = ServiceState(p.id, p.exposure, lan = addresses.map { LanEndpoint(p.id, it, port, "https://$it:$port/") })
            } catch (e: Exception) {
                started.forEach { runCatching { it.close() } }
                states[p.id] = ServiceState(p.id, p.exposure, lanError = "Could not open port $port: ${e.message}")
                events.error(p.id, "lan_failed", "LAN gateway did not start: ${e.message}")
            }
        }

        // Public tunnel.
        val wantPublic = projects.filter { it.exposure == Exposure.PUBLIC && it.activeDeploymentId != null }
        val url = relayUrl
        val token = runCatching { system.get(SystemSecrets.RELAY_TOKEN) }.getOrNull()
        if (wantPublic.isEmpty() || url == null || token == null) {
            stopTunnel()
            publicHandlers = emptyMap()
            if (wantPublic.isNotEmpty()) {
                _tunnelStatus.value = TunnelClient.Status(detail = "Set up a relay in Settings to share services publicly")
            }
        } else {
            val names = wantPublic.associate { it.name to handler(it) }
            val servicesChanged = names.keys != publicHandlers.keys
            publicHandlers = names
            if (tunnel == null || tunnelConfig != (url to token)) {
                // First use, or the relay URL or device token changed in Settings: reconnect with
                // the new values (this also retries after the relay rejected an old token).
                stopTunnel()
                val t = TunnelClient(url, token, services = { publicHandlers }, scope = scope, probes = probes, networkGeneration = generation)
                tunnel = t
                tunnelConfig = url to token
                tunnelStatusJob = scope.launch { t.status.collect { s -> _tunnelStatus.value = s; publishPublic(s) } }
                t.start()
            } else if (servicesChanged) {
                // Re-announce the new set of services (HELLO is sent on connect).
                tunnel?.refresh()
            }
        }
        for (p in projects.filter { it.exposure == Exposure.PUBLIC }) {
            val s = _tunnelStatus.value
            states[p.id] = ServiceState(p.id, p.exposure, publicUrl = s.publicUrls[p.name], publicVerified = p.name in s.verifiedServices)
        }
        for (p in projects.filter { it.exposure == Exposure.LOCAL }) states[p.id] = ServiceState(p.id, Exposure.LOCAL)
        _services.value = states
    }

    private fun publishPublic(s: TunnelClient.Status) {
        val byName = store.projects().filter { it.exposure == Exposure.PUBLIC }.associateBy { it.name }
        _services.update { current ->
            val updated = current.toMutableMap()
            for (p in byName.values) {
                // Clear a URL from an earlier session when the relay no longer reports one.
                updated[p.id] = ServiceState(p.id, Exposure.PUBLIC, publicUrl = s.publicUrls[p.name], publicVerified = p.name in s.verifiedServices)
            }
            updated
        }
    }

    internal fun handler(p: Project): GatewayHandler = handlers.getOrPut(p.id) {
        GatewayHandler(
            serviceName = p.name,
            upstream = { upstreamFor(p.id) },
            auth = TokenAuthenticator(accessToken(p.id)),
            guard = guard,
            localResponder = probes::respond,
        )
    }

    /** Only route to a workload that is actually serving; otherwise the gateway answers 503. */
    private fun upstreamFor(projectId: String): Upstream? {
        val snap = supervisor.snapshot(projectId) ?: return null
        if (snap.state != WorkloadState.RUNNING && snap.state != WorkloadState.DEGRADED) return null
        val p = store.project(projectId) ?: return null
        val dep = p.activeDeploymentId?.let { deployments.get(it) } ?: return null
        val port = deployments.manifestOf(dep)?.ports?.firstOrNull()?.port ?: return null
        return Upstream(port = port)
    }

    fun trafficFor(projectId: String) = handlers[projectId]?.stats

    private fun nextGatewayPort(): Int {
        val used = store.projects(includeDeleted = true).mapNotNull { it.gatewayPort }.toSet()
        var port = 9443
        while (port in used) port++
        return port
    }

    // region TLS

    /** SHA-256 fingerprint of the LAN certificate, for clients that pin it. */
    fun certificateFingerprint(): String? = runCatching {
        val cert = keyStore().getCertificate(TLS_ALIAS) as? X509Certificate ?: return null
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString(":") { "%02X".format(it) }
    }.getOrNull()

    @Volatile private var cachedFactory: SSLServerSocketFactory? = null

    /**
     * TLS for LAN traffic with a self-signed certificate whose private key lives in the Android
     * Keystore and never leaves it. Clients verify it by fingerprint (shown in the app) rather than
     * by a CA, since no public CA can issue certificates for private addresses.
     */
    internal fun tlsFactory(): SSLServerSocketFactory {
        cachedFactory?.let { return it }
        val ks = keyStore()
        if (!ks.containsAlias(TLS_ALIAS)) {
            val start = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
            val end = Calendar.getInstance().apply { add(Calendar.YEAR, 10) }
            val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            gen.initialize(
                KeyGenParameterSpec.Builder(TLS_ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setCertificateSubject(X500Principal("CN=PocketHost device gateway"))
                    .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
                    .setCertificateNotBefore(start.time)
                    .setCertificateNotAfter(end.time)
                    .build(),
            )
            gen.generateKeyPair()
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, null)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, null, SecureRandom())
        return ctx.serverSocketFactory.also { cachedFactory = it }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    // endregion

    companion object {
        private const val TLS_ALIAS = "pockethost.gateway.tls.v1"
        const val KEY_RELAY_URL = "relay.url"
    }
}
