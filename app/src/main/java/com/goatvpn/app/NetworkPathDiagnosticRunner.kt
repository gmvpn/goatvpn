package com.goatvpn.app

import android.net.Network
import java.net.Proxy

/**
 * IPv4/IPv6 DNS/TCP/TLS/HTTP path diagnostics were intentionally retired.
 * This fail-closed stub preserves binary/source call compatibility for older
 * diagnostic callers while ensuring no address-family probes can run.
 */
internal object NetworkPathDiagnosticRunner {
    fun run(
        path: String,
        testRunId: String,
        network: Network? = null,
        proxy: Proxy? = null,
        engine: String = if (network != null) "ACTIVE_TUNNEL" else "UNKNOWN_SOCKS_ENGINE"
    ): String {
        throw UnsupportedOperationException(
            "IPv4/IPv6 path diagnostics are disabled by GoatVPN policy"
        )
    }
}
