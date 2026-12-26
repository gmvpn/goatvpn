package com.gmvpn.engine.hiddify

import com.hiddify.core.api.v2.hcore.OutboundInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddifyCoreProtoContractTest {
    @Test
    fun uploadQueuedUsesPinnedCoreField33() {
        val decoded = OutboundInfo.ADAPTER.decode(byteArrayOf(0x88.toByte(), 0x02, 0x01))
        assertTrue(decoded.uploadQueued)
        assertFalse(decoded.downloadQueued)
    }

    @Test
    fun downloadQueuedUsesPinnedCoreField34() {
        val decoded = OutboundInfo.ADAPTER.decode(byteArrayOf(0x90.toByte(), 0x02, 0x01))
        assertTrue(decoded.downloadQueued)
        assertFalse(decoded.uploadQueued)
    }
}
