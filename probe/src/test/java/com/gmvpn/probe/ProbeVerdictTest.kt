package com.gmvpn.probe

import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeVerdictTest {
    @Test
    fun overallPassRequiresBothHealthAndSpeedPass() {
        assertEquals("PASS", ProbeVerdict.overall("PASS", "PASS"))
        assertEquals("FAIL", ProbeVerdict.overall("PASS", "FAIL"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("PASS", "INCONCLUSIVE"))
    }

    @Test
    fun healthFailureAndSkippedSpeedRemainFailure() {
        assertEquals("FAIL", ProbeVerdict.overall("FAIL", "SKIPPED"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("INCONCLUSIVE", "SKIPPED"))
    }

    @Test
    fun speedIsSkippedWhenHealthDoesNotPass() {
        assertEquals("FAIL", ProbeVerdict.overall("FAIL", null))
        assertEquals("SKIPPED", ProbeVerdict.speed("FAIL", null))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("INCONCLUSIVE", null))
        assertEquals("SKIPPED", ProbeVerdict.speed("INCONCLUSIVE", null))
    }

    @Test
    fun unknownHealthOrSpeedVerdictFailsClosed() {
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("UNKNOWN", null))
        assertEquals("INCONCLUSIVE", ProbeVerdict.speed("PASS", "UNKNOWN"))
    }
}
