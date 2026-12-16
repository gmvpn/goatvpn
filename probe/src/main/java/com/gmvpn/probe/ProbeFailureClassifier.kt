package com.gmvpn.probe

/** Stable, actionable failure labels for diagnostic logs and user-visible results. */
internal object ProbeFailureClassifier {
    fun classify(message: String?): String {
        val value = message.orEmpty().lowercase()
        return when {
            "reality verification failed" in value ||
                ("reality" in value && ("public key" in value || "short id" in value || "verification" in value)) -> "REMOTE_REALITY_AUTH"
            "tls" in value && ("handshake" in value || "certificate" in value || "alert" in value) -> "TLS_HANDSHAKE"
            "unsupported" in value && ("transport" in value || "feature" in value) -> "UNSUPPORTED_TRANSPORT"
            "unsupported" in value -> "UNSUPPORTED_FEATURE"
            "invalid" in value && ("config" in value || "json" in value || "outbound" in value) -> "CONFIG_INVALID"
            "timeout" in value || "timed out" in value || "sockettimeoutexception" in value -> "NETWORK_TIMEOUT"
            "connection refused" in value || "econnrefused" in value -> "LOCAL_SOCKS_OR_CONNECTION_REFUSED"
            "dns" in value || "unknownhostexception" in value -> "DNS_FAILURE"
            "cellular binding" in value || "network is no longer bound" in value || "irancell" in value -> "CELLULAR_BINDING_LOST"
            else -> "CORE_OR_NETWORK_ERROR"
        }
    }

    fun explain(message: String?): String = "[${'$'}{classify(message)}] ${'$'}{message.orEmpty().ifBlank { "No error detail supplied" }}"
}
