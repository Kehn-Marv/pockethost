package dev.pockethost.resource

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import dev.pockethost.core.resource.ResourceSnapshot
import dev.pockethost.core.resource.ThermalState
import dev.pockethost.core.supervisor.ProcessMetrics
import java.io.File

/**
 * Reads device resources through public Android APIs only.
 *
 * Limits of what is measurable on stock Android are reported honestly elsewhere: system-wide CPU
 * usage is not readable by apps since Android 8, so CPU is reported per workload process (from its
 * own /proc entry, which the app may read because it owns the process), not for the whole device.
 */
class DeviceMonitor(context: Context) : ProcessMetrics {

    private val appContext = context.applicationContext
    private val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    data class Battery(val percent: Int, val charging: Boolean, val temperatureC: Float?)
    data class StorageInfo(val freeBytes: Long, val totalBytes: Long)

    fun snapshot(activeWorkloads: Int): ResourceSnapshot {
        val mem = ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
        val battery = battery()
        return ResourceSnapshot(
            availableMemoryMb = mem.availMem / (1024 * 1024),
            totalMemoryMb = mem.totalMem / (1024 * 1024),
            lowMemory = mem.lowMemory,
            batteryPercent = battery.percent,
            charging = battery.charging,
            thermal = thermal(),
            activeWorkloads = activeWorkloads,
        )
    }

    fun battery(): Battery {
        val intent: Intent? = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val temp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }?.let { it / 10f }
        val percent = if (level >= 0 && scale > 0) (level * 100 / scale) else 100
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return Battery(percent, charging, temp)
    }

    fun thermal(): ThermalState = when (powerManager.currentThermalStatus) {
        PowerManager.THERMAL_STATUS_NONE -> ThermalState.NONE
        PowerManager.THERMAL_STATUS_LIGHT -> ThermalState.LIGHT
        PowerManager.THERMAL_STATUS_MODERATE -> ThermalState.MODERATE
        PowerManager.THERMAL_STATUS_SEVERE -> ThermalState.SEVERE
        PowerManager.THERMAL_STATUS_CRITICAL -> ThermalState.CRITICAL
        PowerManager.THERMAL_STATUS_EMERGENCY, PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalState.SHUTDOWN
        else -> ThermalState.NONE
    }

    fun storage(): StorageInfo {
        val stat = StatFs(appContext.filesDir.absolutePath)
        return StorageInfo(stat.availableBytes, stat.totalBytes)
    }

    fun isIgnoringBatteryOptimizations(): Boolean =
        powerManager.isIgnoringBatteryOptimizations(appContext.packageName)

    fun isPowerSaveMode(): Boolean = powerManager.isPowerSaveMode

    fun isDeviceIdle(): Boolean = powerManager.isDeviceIdleMode

    /** Resident set size of a process we own, from /proc/<pid>/status. */
    override fun rssKb(pid: Long): Long? = try {
        File("/proc/$pid/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }
                ?.substringAfter(':')?.trim()?.substringBefore(' ')?.toLongOrNull()
        }
    } catch (_: Exception) {
        null
    }

    /** Cumulative CPU time (user+system) of a process we own, in clock ticks. */
    fun cpuTicks(pid: Long): Long? = try {
        val stat = File("/proc/$pid/stat").readText()
        // Fields after the parenthesised command name; utime and stime are fields 14 and 15.
        val after = stat.substringAfterLast(") ").split(' ')
        val utime = after.getOrNull(11)?.toLongOrNull() ?: 0
        val stime = after.getOrNull(12)?.toLongOrNull() ?: 0
        utime + stime
    } catch (_: Exception) {
        null
    }

    /** True if [pid] is alive and its command line contains [marker]. Guards against PID reuse. */
    fun processMatches(pid: Long, marker: String): Boolean = try {
        val cmdline = File("/proc/$pid/cmdline").readBytes().toString(Charsets.UTF_8)
        cmdline.contains(marker)
    } catch (_: Exception) {
        false
    }

    fun deviceSummary(): String = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.SUPPORTED_ABIS.firstOrNull()}"
}
