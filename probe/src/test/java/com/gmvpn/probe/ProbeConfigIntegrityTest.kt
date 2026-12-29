package com.gmvpn.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ProbeConfigIntegrityTest {
    @Test
    fun sha256UsesExactUtf8Content() {
        assertEquals(
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
            ProbeConfigIntegrity.sha256("hello")
        )
        assertNotEquals(
            ProbeConfigIntegrity.sha256("vless://id@example.com:443?a=1&b=2"),
            ProbeConfigIntegrity.sha256("vless://id@example.com:443?b=2&a=1")
        )
    }

    @Test
    fun legacyMd5RemainsStableForExistingQueueIds() {
        assertEquals(
            "5d41402abc4b2a76b9719d911017c592",
            ProbeConfigIntegrity.legacyMd5("hello")
        )
    }
}
