package com.gmvpn.probe

/** Backend-compatible download verdict and throughput calculations. */
internal object ProbeSpeedPolicy {
    const val PROXY_TARGET_BYTES = 512L * 1024L
    const val DIRECT_CONTROL_TARGET_BYTES = PROXY_TARGET_BYTES
    const val CLOUDFLARE_DOWNLOAD_URL = "https://speed.cloudflare.com/__down?bytes=524288"

    fun isPass(bytesRead: Long, targetBytes: Long): Boolean =
        targetBytes > 0L && bytesRead >= targetBytes

    /** Decimal KB/s, measured over body transfer only; TTFB is reported separately. */
    fun throughputKbps(bytesRead: Long, bodyDurationMs: Long): Double? {
        if (bytesRead <= 0L || bodyDurationMs <= 0L) return null
        return bytesRead / 1000.0 / (bodyDurationMs / 1000.0)
    }
}
