package com.gmvpn.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeSpeedPolicyTest {
    @Test fun probeUsesExactly512KiBForProxyAndDirectControl() {
        assertEquals(512L * 1024L, ProbeSpeedPolicy.PROXY_TARGET_BYTES)
        assertEquals(ProbeSpeedPolicy.PROXY_TARGET_BYTES, ProbeSpeedPolicy.DIRECT_CONTROL_TARGET_BYTES)
    }

    @Test fun hiddifyCoreTimeoutFor512KiBIncludesBothCorePhasesAndStreamMargin() {
        assertEquals(62_000L, ProbeSpeedPolicy.hiddifyTimeoutMillis(512L * 1024L))
        assertEquals(70_000L, ProbeSpeedPolicy.hiddifyResultTimeoutMillis(512L * 1024L))
    }

    @Test fun hiddifyTimeoutScalesBy256KiBPerSecondAfterBothCorePhases() {
        assertEquals(80_000L, ProbeSpeedPolicy.hiddifyTimeoutMillis(5L * 1024L * 1024L))
        assertEquals(260_000L, ProbeSpeedPolicy.hiddifyTimeoutMillis(50L * 1024L * 1024L))
    }

    @Test fun exactlyHalfDoesNotPassButMoreThanHalfPasses() {
        val target = 512L * 1024L
        assertFalse(ProbeSpeedPolicy.isPass(target / 2L, target))
        assertTrue(ProbeSpeedPolicy.isPass(target / 2L + 1L, target))
        assertTrue(ProbeSpeedPolicy.isPass(target, target))
    }

    @Test fun throughputUsesBodyDurationAndExcludesTtfb() {
        assertEquals(64.0, ProbeSpeedPolicy.throughputKbps(256_000L, 4_000L)!!, 0.0001)
    }

    @Test fun timeoutPartialThroughputUsesFullElapsedBodyDuration() {
        assertEquals(4.0, ProbeSpeedPolicy.throughputKbps(100_000L, 25_000L)!!, 0.0001)
    }

    @Test fun yieldedBackendCycleRequestsImmediateResumeEvenBeforeNextRunAt() {
        assertTrue(backendCycleNeedsResume("yielded", "cycle_yielded_pending_resume"))
        assertTrue(backendCycleNeedsResume("yielded", ""))
        assertTrue(backendCycleNeedsResume("idle", "cycle_yielded_pending_resume"))
        assertFalse(backendCycleNeedsResume("completed", "completed"))
        assertFalse(backendCycleNeedsResume("running", "running"))
    }

    @Test fun emptyOrInvalidMeasurementHasNoSpeed() {
        assertNull(ProbeSpeedPolicy.throughputKbps(0L, 5_000L))
        assertNull(ProbeSpeedPolicy.throughputKbps(100L, 0L))
        assertFalse(ProbeSpeedPolicy.isPass(100L, 0L))
    }
}
