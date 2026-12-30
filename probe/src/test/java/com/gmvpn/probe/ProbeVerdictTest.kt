package com.gmvpn.probe

import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeVerdictTest {
    @Test
    fun overallUsesOnlyDownloadResult() {
        assertEquals("PASS", ProbeVerdict.overall("PASS", "PASS"))
        assertEquals("FAIL", ProbeVerdict.overall("PASS", "FAIL"))
        assertEquals("PASS", ProbeVerdict.overall("FAIL", "PASS"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("FAIL", "INCONCLUSIVE"))
        assertEquals("PASS", ProbeVerdict.overall("INCONCLUSIVE", "PASS"))
        assertEquals("PASS", ProbeVerdict.overall(null, "PASS"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("PASS", null))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("PASS", "SKIPPED"))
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
