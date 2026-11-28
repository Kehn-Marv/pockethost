package dev.pockethost.core.resource

import dev.pockethost.core.manifest.ResourceProfile

/**
 * Android thermal severity, mirroring `PowerManager.THERMAL_STATUS_*` so the Android layer can map
 * directly onto it.
 */
enum class ThermalState { NONE, LIGHT, MODERATE, SEVERE, CRITICAL, SHUTDOWN }

/**
 * A point-in-time view of device resources, provided by the Android layer.
 */
data class ResourceSnapshot(
    val availableMemoryMb: Long,
    val totalMemoryMb: Long,
    val lowMemory: Boolean,
    val batteryPercent: Int,
    val charging: Boolean,
    val thermal: ThermalState,
    val activeWorkloads: Int,
)

/**
 * Admission limits derived from the active [ResourceProfile]. These are deliberately conservative:
 * the goal is that one misbehaving project cannot exhaust the phone.
 */
data class ResourceLimits(
    val maxConcurrentWorkloads: Int,
    val minFreeMemoryMb: Long,
    val minBatteryPercentOnUnplugged: Int,
    val maxThermalToStart: ThermalState,
) {
    companion object {
        fun forProfile(profile: ResourceProfile): ResourceLimits = when (profile) {
            ResourceProfile.BATTERY_SAVER -> ResourceLimits(
                maxConcurrentWorkloads = 1,
                minFreeMemoryMb = 400,
                minBatteryPercentOnUnplugged = 30,
                maxThermalToStart = ThermalState.LIGHT,
            )
            ResourceProfile.BALANCED -> ResourceLimits(
                maxConcurrentWorkloads = 3,
                minFreeMemoryMb = 250,
                minBatteryPercentOnUnplugged = 15,
                maxThermalToStart = ThermalState.MODERATE,
            )
            ResourceProfile.PERFORMANCE -> ResourceLimits(
                maxConcurrentWorkloads = 6,
                minFreeMemoryMb = 150,
                minBatteryPercentOnUnplugged = 5,
                maxThermalToStart = ThermalState.SEVERE,
            )
        }
    }
}

/**
 * The reason a start was refused, so the UI can explain it honestly instead of silently failing.
 */
enum class AdmissionDenialReason {
    TOO_MANY_WORKLOADS,
    LOW_MEMORY,
    LOW_BATTERY,
    THERMAL,
}

sealed interface Admission {
    data object Allowed : Admission
    data class Denied(val reason: AdmissionDenialReason, val message: String) : Admission
}

/**
 * Pure admission control: given a device [ResourceSnapshot] and [ResourceLimits], decide whether a
 * new workload may start. Separated from any Android API so it can be exhaustively tested.
 */
object AdmissionControl {
    fun canStart(snapshot: ResourceSnapshot, limits: ResourceLimits): Admission {
        if (snapshot.activeWorkloads >= limits.maxConcurrentWorkloads) {
            return Admission.Denied(
                AdmissionDenialReason.TOO_MANY_WORKLOADS,
                "Already running ${snapshot.activeWorkloads} workloads (limit ${limits.maxConcurrentWorkloads} for this profile)",
            )
        }
        if (snapshot.lowMemory || snapshot.availableMemoryMb < limits.minFreeMemoryMb) {
            return Admission.Denied(
                AdmissionDenialReason.LOW_MEMORY,
                "Only ${snapshot.availableMemoryMb} MB free (need ${limits.minFreeMemoryMb} MB)",
            )
        }
        if (!snapshot.charging && snapshot.batteryPercent < limits.minBatteryPercentOnUnplugged) {
            return Admission.Denied(
                AdmissionDenialReason.LOW_BATTERY,
                "Battery at ${snapshot.batteryPercent}% on battery power (need ${limits.minBatteryPercentOnUnplugged}%)",
            )
        }
        if (snapshot.thermal.ordinal > limits.maxThermalToStart.ordinal) {
            return Admission.Denied(
                AdmissionDenialReason.THERMAL,
                "Device is thermally throttled (${snapshot.thermal})",
            )
        }
        return Admission.Allowed
    }

    /**
     * Whether an already-running workload should be shed to protect the device. Stricter conditions
     * than [canStart]: we only stop running work when things are genuinely bad.
     */
    fun shouldShedLoad(snapshot: ResourceSnapshot): Boolean =
        snapshot.thermal.ordinal >= ThermalState.SEVERE.ordinal ||
            (snapshot.lowMemory && snapshot.availableMemoryMb < 80)
}
