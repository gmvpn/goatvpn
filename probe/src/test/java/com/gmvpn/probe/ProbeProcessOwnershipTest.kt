package com.gmvpn.probe

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeProcessOwnershipTest {
    @Test fun newerServiceInvalidatesOlderShutdownLease() {
        val oldToken = ProbeProcessOwnership.claim()
        val newToken = ProbeProcessOwnership.claim()
        assertFalse(ProbeProcessOwnership.isCurrent(oldToken))
        assertTrue(ProbeProcessOwnership.isCurrent(newToken))
    }

    @Test fun staleCallbackCannotRegainOwnership() {
        val oldToken = ProbeProcessOwnership.claim()
        val currentToken = ProbeProcessOwnership.claim()
        assertFalse(ProbeProcessOwnership.isCurrent(oldToken))
        assertTrue(ProbeProcessOwnership.isCurrent(currentToken))
        assertFalse(ProbeProcessOwnership.isCurrent(oldToken))
    }
}
