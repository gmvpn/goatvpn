package com.gmvpn.probe

import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeVerdictTest {
    @Test
    fun overallPreservesHealthIndependentlyOfSpeed() {
        assertEquals("PASS", ProbeVerdict.overall("PASS", "PASS"))
        assertEquals("PASS", ProbeVerdict.overall("PASS", "FAIL"))
        assertEquals("PASS", ProbeVerdict.overall("PASS", "INCONCLUSIVE"))
        assertEquals("PASS", ProbeVerdict.overall("PASS", "SKIPPED"))
    }

    @Test
    fun healthFailureAndInconclusiveRemainOverallVerdict() {
        assertEquals("FAIL", ProbeVerdict.overall("FAIL", "SKIPPED"))
        assertEquals("FAIL", ProbeVerdict.overall("FAIL", "PASS"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("INCONCLUSIVE", "SKIPPED"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("INCONCLUSIVE", "PASS"))
    }

    @Test
    fun speedIsIndependentOfHealthVerdict() {
        assertEquals("PASS", ProbeVerdict.speed("FAIL", "PASS"))
        assertEquals("PASS", ProbeVerdict.speed("INCONCLUSIVE", "PASS"))
        assertEquals("PASS", ProbeVerdict.speed("UNKNOWN", "PASS"))
        assertEquals("FAIL", ProbeVerdict.speed("FAIL", "FAIL"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.speed("FAIL", null))
    }

    @Test
    fun speedVerdictRemainsIndependentAfterHealthPass() {
        assertEquals("PASS", ProbeVerdict.speed("PASS", "PASS"))
        assertEquals("FAIL", ProbeVerdict.speed("PASS", "FAIL"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.speed("PASS", "INCONCLUSIVE"))
        assertEquals("INCONCLUSIVE", ProbeVerdict.speed("PASS", null))
    }

    @Test
    fun unknownHealthOrSpeedVerdictFailsClosed() {
        assertEquals("INCONCLUSIVE", ProbeVerdict.overall("UNKNOWN", null))
        assertEquals("INCONCLUSIVE", ProbeVerdict.speed("PASS", "UNKNOWN"))
    }
}
