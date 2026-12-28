package com.gmvpn.engine.hiddify

import com.hiddify.core.api.v2.hcore.OutboundInfo
import com.hiddify.core.api.v2.hcore.StartRequest
import org.junit.Assert.assertArrayEquals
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
        // Field 3 is google.protobuf.Timestamp; verify the exact wire round-trip.
        val encodedTimestamp = byteArrayOf(0x1A, 0x04, 0x08, 0x01, 0x10, 0x00)
        val decoded = OutboundInfo.ADAPTER.decode(encodedTimestamp)
        assertArrayEquals(encodedTimestamp, OutboundInfo.ADAPTER.encode(decoded))
    }

    @Test
    fun hotReloadUsesThePinnedCoreStartRequestContract() {
        val request = StartRequest(
            config_path = "/cache/parsed-profiles/profile.conf",
            config_name = "profile-sha256",
            disable_memory_limit = false,
            delay_start = false,
        )
        val decoded = StartRequest.ADAPTER.decode(StartRequest.ADAPTER.encode(request))
        assertEquals(request.config_path, decoded.config_path)
        assertEquals(request.config_name, decoded.config_name)
        assertEquals(request.disable_memory_limit, decoded.disable_memory_limit)
        assertEquals(request.delay_start, decoded.delay_start)
    }
}
