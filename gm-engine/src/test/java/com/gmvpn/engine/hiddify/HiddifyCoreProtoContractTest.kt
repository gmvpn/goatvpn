package com.gmvpn.engine.hiddify

import com.hiddify.core.api.v2.hcore.OutboundInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddifyCoreProtoContractTest {
    @Test
    fun uploadQueuedUsesPinnedCoreField33() {
        val decoded = OutboundInfo.ADAPTER.decode(byteArrayOf(0x88.toByte(), 0x02, 0x01))
        assertTrue(decoded.upload_queued)
        assertFalse(decoded.download_queued)
    }

    @Test
    fun downloadQueuedUsesPinnedCoreField34() {
        val decoded = OutboundInfo.ADAPTER.decode(byteArrayOf(0x90.toByte(), 0x02, 0x01))
        assertTrue(decoded.download_queued)
        assertFalse(decoded.upload_queued)
    }
    @Test
    fun urlTestTimestampUsesGoogleTimestampWireEncoding() {
        // OutboundInfo.url_test_time is google.protobuf.Timestamp field 3 in Hiddify Core.
        val decoded = OutboundInfo.ADAPTER.decode(
            byteArrayOf(0x1A, 0x04, 0x08, 0x01, 0x10, 0x00),
        )
        assertEquals(1L, decoded.url_test_time?.seconds)
        assertEquals(0, decoded.url_test_time?.nanos)
    }

}
