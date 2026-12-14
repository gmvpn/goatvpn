package com.gmvpn.probe

/** Backend-compatible download verdict and throughput calculations. */
internal object ProbeSpeedPolicy {
    fun isPass(bytesRead: Long, targetBytes: Long): Boolean =
        targetBytes > 0L && bytesRead >= targetBytes

    /** Decimal KB/s, measured over body transfer only; TTFB is reported separately. */
    fun throughputKbps(bytesRead: Long, bodyDurationMs: Long): Double? {
        if (bytesRead <= 0L || bodyDurationMs <= 0L) return null
        return bytesRead / 1000.0 / (bodyDurationMs / 1000.0)
    }
}
