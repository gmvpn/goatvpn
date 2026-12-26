package com.gmvpn.probe

import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeFailureClassifierTest {
    @Test fun realityAuthIsDistinct() = assertEquals("REMOTE_REALITY_AUTH", ProbeFailureClassifier.classify("reality verification failed"))
    @Test fun tlsHandshakeIsDistinct() = assertEquals("TLS_HANDSHAKE", ProbeFailureClassifier.classify("TLS handshake failure"))
    @Test fun unsupportedTransportIsDistinct() = assertEquals("UNSUPPORTED_TRANSPORT", ProbeFailureClassifier.classify("unsupported transport feature"))
    @Test fun genericTimeoutRemainsCompatible() = assertEquals("NETWORK_TIMEOUT", ProbeFailureClassifier.classify("SocketTimeoutException"))
    @Test fun connectTimeoutIsDistinct() = assertEquals("CONNECT_TIMEOUT", ProbeFailureClassifier.classify("Connect timed out"))
    @Test fun outboundDialTimeoutIsDistinct() = assertEquals("OUTBOUND_DIAL_TIMEOUT", ProbeFailureClassifier.classify("dial tcp 185.242.5.218:1270: i/o timeout"))
    @Test fun unreachableNetworkIsDistinct() = assertEquals("NETWORK_UNREACHABLE", ProbeFailureClassifier.classify("network is unreachable"))
    @Test fun readTimeoutIsDistinct() = assertEquals("READ_TIMEOUT", ProbeFailureClassifier.classify("Read timed out"))
    @Test fun dnsFailureIsDistinct() = assertEquals("DNS_FAILURE", ProbeFailureClassifier.classify("UnknownHostException"))
    @Test fun androidNetworkBindingEpermIsNotProtocolIncompatibility() = assertEquals("NETWORK_BINDING_PERMISSION", ProbeFailureClassifier.classify("Binding socket to network failed: EPERM (Operation not permitted)"))
    @Test fun localSocksFailureIsDistinct() = assertEquals("LOCAL_SOCKS_FAILURE", ProbeFailureClassifier.classify("SOCKS proxy connection failed"))
    @Test fun httpStatusIsDistinct() = assertEquals("HTTP_STATUS", ProbeFailureClassifier.classify("HTTP 403 status code"))
    @Test fun bodyTransferFailureIsDistinct() = assertEquals("BODY_TRANSFER", ProbeFailureClassifier.classify("unexpected end of stream"))
}
