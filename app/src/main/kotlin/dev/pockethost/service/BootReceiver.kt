package dev.pockethost.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.pockethost.PocketHostApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles BOOT_COMPLETED and MY_PACKAGE_REPLACED.
 *
 * After a reboot, hosting resumes only when the user left Hosting Mode on and enabled "Start on
 * boot". After an app update it resumes whenever Hosting Mode was on, because the update (not the
 * user) stopped it. Both broadcasts are on Android's list of situations in which an app may start
 * a foreground service from the background. Nothing runs after a force-stop until the user opens
 * PocketHost again, because Android does not deliver these broadcasts to force-stopped apps.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val graph = (context.applicationContext as PocketHostApp).graph
                val what = if (action == Intent.ACTION_BOOT_COMPLETED) "Device booted" else "PocketHost was updated"
                val hosting = graph.hosting
                when {
                    !hosting.enabled.value -> graph.events.info(null, "boot", "$what; Hosting Mode was off")
                    action == Intent.ACTION_BOOT_COMPLETED && !hosting.startOnBoot ->
                        graph.events.info(null, "boot", "$what; Hosting Mode not resumed because Start on boot is off")
                    HostingService.start(context) -> graph.events.info(null, "boot", "$what; Hosting Mode resumed")
                    else -> graph.events.warn(null, "boot", "$what; Android did not allow Hosting Mode to resume. Open PocketHost to restart it.")
                }
            } finally {
                pending.finish()
            }
        }
    }
}
