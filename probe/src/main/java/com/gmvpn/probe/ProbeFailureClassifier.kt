package com.gmvpn.probe

/** Stable, actionable failure labels for diagnostic logs and user-visible results. */
internal object ProbeFailureClassifier {
    fun classify(message: String?): String {
        val value = message.orEmpty().lowercase()
        return when {
            "reality verification failed" in value ||
                ("reality" in value && ("public key" in value || "short id" in value || "verification" in value)) -> "REMOTE_REALITY_AUTH"
            "unsupported" in value && ("transport" in value || "feature" in value) -> "UNSUPPORTED_TRANSPORT"
            "unsupported" in value -> "UNSUPPORTED_FEATURE"
            "cellular binding" in value || "network is no longer bound" in value || "irancell" in value -> "CELLULAR_BINDING_LOST"
            "eperm" in value || "operation not permitted" in value ||
                "binding socket to network" in value -> "NETWORK_BINDING_PERMISSION"
            "sslhandshakeexception" in value || "tls handshake" in value ||
                ("tls" in value && ("certificate" in value || "alert" in value)) -> "TLS_HANDSHAKE"
            "unknownhostexception" in value || "no address associated with hostname" in value ||
                "dns resolution" in value || "name or service not known" in value -> "DNS_FAILURE"
            ("dial tcp" in value && ("i/o timeout" in value || "timeout" in value)) ||
                "context deadline exceeded" in value -> "OUTBOUND_DIAL_TIMEOUT"
            "no route to host" in value || "network is unreachable" in value -> "NETWORK_UNREACHABLE"
            "connection reset" in value || "econnreset" in value -> "CONNECTION_RESET"
            "connect timed out" in value || "connection timeout" in value -> "CONNECT_TIMEOUT"
            "read timed out" in value || "response timeout" in value -> "READ_TIMEOUT"
            "socks" in value && ("proxy" in value || "connection" in value || "failed" in value) -> "LOCAL_SOCKS_FAILURE"
            "connection refused" in value || "econnrefused" in value -> "CONNECTION_REFUSED"
            "http " in value && (value.contains(" 4") || value.contains(" 5") ||
                "http status" in value || "status code" in value) -> "HTTP_STATUS"
            "unexpected end of stream" in value || "eofexception" in value ||
                "incomplete response" in value || "body transfer" in value -> "BODY_TRANSFER"
            "invalid" in value && ("config" in value || "json" in value || "outbound" in value) -> "CONFIG_INVALID"
            "startxray" in value || "core startup" in value || "libxray" in value -> "CORE_STARTUP"
            "timeout" in value || "timed out" in value || "sockettimeoutexception" in value -> "NETWORK_TIMEOUT"
            else -> "CORE_OR_NETWORK_ERROR"
        }
    }

    fun explain(message: String?): String =
        "[${classify(message)}] ${message.orEmpty().ifBlank { "No error detail supplied" }}"
}
