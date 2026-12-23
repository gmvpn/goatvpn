package com.gmvpn.probe

import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeVerdictTest {
    @Test
    fun overallUsesOnlySpeedVerdictAndIgnoresHealth() {
        assertEquals("PASS", ProbeVerdict.overall("FAIL", "PASS"))
        assertEquals("FAIL", ProbeVerdict.overall("PASS", "FAIL"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("PASS", "INCONCLUSIVE"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("PASS", "SKIPPED"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("PASS", null))
    }

    @Test
    fun speedVerdictUsesOnlySpeedMeasurement() {
        assertEquals("PASS", ProbeVerdict.speed("FAIL", "PASS"))
        assertEquals("FAIL", ProbeVerdict.speed("INCONCLUSIVE", "FAIL"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.speed("PASS", null))
    }
}
