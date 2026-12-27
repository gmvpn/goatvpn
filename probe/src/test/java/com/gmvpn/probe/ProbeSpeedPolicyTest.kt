package com.gmvpn.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeSpeedPolicyTest {
    @Test fun directControlUsesTheSameTargetSizeAsProxySpeedTest() {
        assertEquals(512L * 1024L, ProbeSpeedPolicy.PROXY_TARGET_BYTES)
        assertEquals(ProbeSpeedPolicy.PROXY_TARGET_BYTES, ProbeSpeedPolicy.DIRECT_CONTROL_TARGET_BYTES)
        assertEquals("https://speed.cloudflare.com/__down?bytes=524288", ProbeSpeedPolicy.CLOUDFLARE_DOWNLOAD_URL)
        assertEquals("https://speed.cloudflare.com/__down?bytes=524288", ProbeSpeedPolicy.CLOUDFLARE_DOWNLOAD_URL)
    }

    @Test fun completeTransferPassesEvenWhenItTakesLongerThanFiveSeconds() {
        assertTrue(ProbeSpeedPolicy.isPass(512L * 1024L, 512L * 1024L))
        assertEquals(5.83, ProbeSpeedPolicy.throughputKbps(512L * 1024L, 90_000L)!!, 0.02)
    }

    @Test fun incompleteTransferDoesNotPassEvenIfPartialRateIsHigh() {
        assertFalse(ProbeSpeedPolicy.isPass(512L * 1024L - 1L, 512L * 1024L))
        assertEquals(100.0, ProbeSpeedPolicy.throughputKbps(100_000L, 1_000L)!!, 0.0001)
    }

    @Test fun throughputUsesBodyDurationAndExcludesTtfb() {
        assertEquals(128.0, ProbeSpeedPolicy.throughputKbps(512_000L, 4_000L)!!, 0.0001)
    }

    @Test fun timeoutPartialThroughputUsesFullElapsedBodyDuration() {
        // A transfer that ran for 25 seconds before a 5-second inactivity
        // timeout must be measured over all 25 seconds, not only the timeout.
        assertEquals(4.0, ProbeSpeedPolicy.throughputKbps(100_000L, 25_000L)!!, 0.0001)
    }

    @Test fun emptyOrInvalidMeasurementHasNoSpeed() {
        assertNull(ProbeSpeedPolicy.throughputKbps(0L, 5_000L))
        assertNull(ProbeSpeedPolicy.throughputKbps(100L, 0L))
        assertFalse(ProbeSpeedPolicy.isPass(100L, 0L))
    }
}
