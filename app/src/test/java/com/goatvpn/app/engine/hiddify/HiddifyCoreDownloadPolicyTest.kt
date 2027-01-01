package com.goatvpn.app.engine.hiddify

import com.gmvpn.engine.hiddify.HiddifyCoreDownloadPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class HiddifyCoreDownloadPolicyTest {
    @Test
    fun fullTestsUse512KiB() {
        assertEquals(512L * 1024L, HiddifyCoreDownloadPolicy.sizeBytesForTestKind("GENERAL"))
        assertEquals(512L * 1024L, HiddifyCoreDownloadPolicy.sizeBytesForTestKind("ACTIVE"))
    }

    @Test
    fun lightweightTestsUse16KiB() {
        assertEquals(16L * 1024L, HiddifyCoreDownloadPolicy.sizeBytesForTestKind("ACTIVE_LIGHT"))
        assertEquals(16L * 1024L, HiddifyCoreDownloadPolicy.sizeBytesForTestKind("REVERSE_LIGHT"))
    }

    @Test
    fun everyLaneUsesSameCoreDownloadExecutionPolicy() {
        assertEquals(1, HiddifyCoreDownloadPolicy.PARALLEL)
        assertEquals(15_000L, HiddifyCoreDownloadPolicy.RESULT_TIMEOUT_MS)
    }
}
