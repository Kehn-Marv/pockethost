package dev.pockethost.core.resource

import dev.pockethost.core.manifest.ResourceProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdmissionControlTest {

    private fun snapshot(
        availMem: Long = 1000,
        total: Long = 4000,
        lowMemory: Boolean = false,
        battery: Int = 80,
        charging: Boolean = false,
        thermal: ThermalState = ThermalState.NONE,
        active: Int = 0,
    ) = ResourceSnapshot(availMem, total, lowMemory, battery, charging, thermal, active)

    private val balanced = ResourceLimits.forProfile(ResourceProfile.BALANCED)

    @Test
    fun `healthy device allows start`() {
        assertEquals(Admission.Allowed, AdmissionControl.canStart(snapshot(), balanced))
    }

    @Test
    fun `too many workloads is denied`() {
        val d = AdmissionControl.canStart(snapshot(active = 3), balanced)
        assertTrue(d is Admission.Denied)
        assertEquals(AdmissionDenialReason.TOO_MANY_WORKLOADS, (d as Admission.Denied).reason)
    }

    @Test
    fun `low memory is denied`() {
        val d = AdmissionControl.canStart(snapshot(availMem = 100), balanced)
        assertEquals(AdmissionDenialReason.LOW_MEMORY, (d as Admission.Denied).reason)
    }

    @Test
    fun `low battery on unplugged is denied but allowed when charging`() {
        assertTrue(AdmissionControl.canStart(snapshot(battery = 5, charging = false), balanced) is Admission.Denied)
        assertEquals(Admission.Allowed, AdmissionControl.canStart(snapshot(battery = 5, charging = true), balanced))
    }

    @Test
    fun `thermal above profile ceiling is denied`() {
        val d = AdmissionControl.canStart(snapshot(thermal = ThermalState.SEVERE), balanced)
        assertEquals(AdmissionDenialReason.THERMAL, (d as Admission.Denied).reason)
    }

    @Test
    fun `performance profile tolerates more`() {
        val perf = ResourceLimits.forProfile(ResourceProfile.PERFORMANCE)
        assertEquals(Admission.Allowed, AdmissionControl.canStart(snapshot(thermal = ThermalState.SEVERE, active = 5), perf))
    }

    @Test
    fun `battery saver is strict`() {
        val saver = ResourceLimits.forProfile(ResourceProfile.BATTERY_SAVER)
        assertTrue(AdmissionControl.canStart(snapshot(active = 1), saver) is Admission.Denied)
    }

    @Test
    fun `load shedding triggers on severe thermal or critical memory`() {
        assertTrue(AdmissionControl.shouldShedLoad(snapshot(thermal = ThermalState.SEVERE)))
        assertTrue(AdmissionControl.shouldShedLoad(snapshot(lowMemory = true, availMem = 50)))
        assertFalse(AdmissionControl.shouldShedLoad(snapshot()))
    }
}
