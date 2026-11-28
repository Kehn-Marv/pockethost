package dev.pockethost.service

import android.content.Context
import dev.pockethost.core.manifest.ResourceProfile
import dev.pockethost.data.Store
import dev.pockethost.network.ConnectivityMonitor
import dev.pockethost.observability.EventLog
import dev.pockethost.supervisor.Supervisor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Owns Hosting Mode: the user's explicit choice to keep workloads running in the background.
 *
 * PocketHost runs workloads only while Hosting Mode is on, because that is the only time a
 * foreground service keeps the process (and therefore its child processes) alive and unfrozen.
 * The persisted [enabled] flag is the user's intent; [serviceRunning] is what is actually true right
 * now. The UI shows both so it never claims hosting is active when the service was killed.
 */
class HostingController(
    private val context: Context,
    private val store: Store,
    private val supervisor: Supervisor,
    private val connectivity: ConnectivityMonitor,
    private val events: EventLog,
    private val network: dev.pockethost.network.NetworkManager,
    private val telegram: dev.pockethost.telegram.TelegramManager,
    private val jobs: dev.pockethost.jobs.Jobs,
) {
    private val _enabled = MutableStateFlow(store.setting(KEY_ENABLED) == "true")
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _profile = MutableStateFlow(
        store.setting(KEY_PROFILE)?.let { runCatching { ResourceProfile.valueOf(it) }.getOrNull() } ?: ResourceProfile.BALANCED,
    )
    val profile: StateFlow<ResourceProfile> = _profile.asStateFlow()

    var startOnBoot: Boolean
        get() = store.setting(KEY_BOOT) == "true"
        set(value) = store.putSetting(KEY_BOOT, value.toString())

    /** Holds a partial wake lock while hosting so the CPU keeps running with the screen off. */
    var keepCpuAwake: Boolean
        get() = store.setting(KEY_WAKE) != "false"
        set(value) = store.putSetting(KEY_WAKE, value.toString())

    fun setProfile(p: ResourceProfile) {
        store.putSetting(KEY_PROFILE, p.name)
        _profile.value = p
        events.info(null, "profile_changed", "Resource profile set to ${p.name.lowercase().replace('_', ' ')}")
    }

    fun enable() {
        if (!_enabled.value) {
            store.putSetting(KEY_ENABLED, "true")
            _enabled.value = true
            events.info(null, "hosting_on", "Hosting Mode turned on")
        }
        HostingService.start(context)
    }

    suspend fun disable(reason: String = "Hosting Mode turned off") {
        store.putSetting(KEY_ENABLED, "false")
        _enabled.value = false
        telegram.stopAll()
        network.stop()
        supervisor.stopAll(reason)
        HostingService.stop(context)
        events.info(null, "hosting_off", reason)
    }

    /** Called by [HostingService] once it is in the foreground. */
    suspend fun onServiceStarted() {
        _serviceRunning.value = true
        connectivity.start()
        jobs.start()
        // Bring back everything the user wants running.
        for (p in store.projects()) {
            if ((p.desiredRunning || p.autoStart) && p.activeDeploymentId != null && !supervisor.isActive(p.id)) {
                supervisor.start(p.id, profile.value, reason = "Started by Hosting Mode")
            }
        }
        network.start()
        telegram.startAll()
    }

    fun onServiceStopped(byUser: Boolean) {
        _serviceRunning.value = false
        telegram.stopAll()
        network.stop()
        if (!byUser && _enabled.value) {
            events.warn(null, "hosting_interrupted", "The hosting service was stopped by the system; workloads are not running")
        }
    }

    companion object {
        const val KEY_ENABLED = "hosting.enabled"
        const val KEY_BOOT = "hosting.startOnBoot"
        const val KEY_WAKE = "hosting.keepCpuAwake"
        const val KEY_PROFILE = "resources.profile"
    }
}
