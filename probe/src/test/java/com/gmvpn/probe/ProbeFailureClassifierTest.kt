package com.gmvpn.probe

import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeFailureClassifierTest {
    @Test fun realityAuthIsDistinct() = assertEquals("REMOTE_REALITY_AUTH", ProbeFailureClassifier.classify("reality verification failed"))
    @Test fun tlsHandshakeIsDistinct() = assertEquals("TLS_HANDSHAKE", ProbeFailureClassifier.classify("TLS handshake failure"))
    @Test fun unsupportedTransportIsDistinct() = assertEquals("UNSUPPORTED_TRANSPORT", ProbeFailureClassifier.classify("unsupported transport feature"))
    @Test fun timeoutIsDistinct() = assertEquals("NETWORK_TIMEOUT", ProbeFailureClassifier.classify("SocketTimeoutException"))
}
