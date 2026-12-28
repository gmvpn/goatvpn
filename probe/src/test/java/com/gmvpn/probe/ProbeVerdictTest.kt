package com.gmvpn.probe

import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeVerdictTest {
    @Test
    fun overallPreservesHealthIndependentlyOfSpeed() {
        assertEquals("PASS", ProbeVerdict.overall("PASS", "PASS"))
        assertEquals("PASS", ProbeVerdict.overall("PASS", "FAIL"))
        assertEquals("FAIL", ProbeVerdict.overall("FAIL", "PASS"))
        assertEquals("FAIL", ProbeVerdict.overall("FAIL", "INCONCLUSIVE"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("INCONCLUSIVE", "PASS"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall(null, "PASS"))
    }

    @Test
    fun speedVerdictUsesOnlySpeedMeasurement() {
        assertEquals("PASS", ProbeVerdict.speed("FAIL", "PASS"))
        assertEquals("PASS", ProbeVerdict.speed("INCONCLUSIVE", "PASS"))
        assertEquals("FAIL", ProbeVerdict.speed("PASS", "FAIL"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.speed("FAIL", null))
        assertEquals("INCONCLUSIVE", ProbeVerdict.speed("PASS", "SKIPPED"))
        assertEquals("PASS", ProbeVerdict.speed("SKIPPED", "PASS"))
        assertEquals("FAIL", ProbeVerdict.speed("SKIPPED", "FAIL"))
    }
}
