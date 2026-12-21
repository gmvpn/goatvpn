package com.goatvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineFailureClassifierTest {
    @Test fun explicitConfigValidationMarkerIsFallbackEligible() {
        val result = EngineFailureClassifier.classify(
            IllegalStateException(
                "SINGBOX_RUNTIME_START_FAILURE",
                IllegalStateException("SINGBOX_STRUCTURAL_CONFIG_REJECTION: checkConfig")
            )
        )
        assertEquals(EngineFailureClassifier.Kind.STRUCTURAL_CONFIG_REJECTION, result.kind)
        assertTrue(result.fallbackEligible)
    }

    @Test fun networkFailureNeverTriggersFallback() {
        val result = EngineFailureClassifier.classify(java.net.UnknownHostException("dns failed"))
        assertEquals(EngineFailureClassifier.Kind.NETWORK_OR_DOWNLOAD_FAILURE, result.kind)
        assertFalse(result.fallbackEligible)
    }

    @Test fun timeoutNeverTriggersFallback() {
        val result = EngineFailureClassifier.classify(java.net.SocketTimeoutException("read timed out"))
        assertEquals(EngineFailureClassifier.Kind.TIMEOUT_OR_CANCELLED, result.kind)
        assertFalse(result.fallbackEligible)
    }

    @Test fun genericStartupFailureNeverTriggersFallback() {
        val result = EngineFailureClassifier.classify(IllegalStateException("SINGBOX_RUNTIME_START_FAILURE"))
        assertEquals(EngineFailureClassifier.Kind.RUNTIME_START_FAILURE, result.kind)
        assertFalse(result.fallbackEligible)
    }
}
