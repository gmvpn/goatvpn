package com.gmvpn.probe

/** Backend-compatible download verdict and throughput calculations. */
internal object ProbeSpeedPolicy {
    const val PROXY_TARGET_BYTES = 512L * 1024L
    const val DIRECT_CONTROL_TARGET_BYTES = PROXY_TARGET_BYTES
    const val HIDDIFY_SPEED_TEST_CONNECT_TIMEOUT_MS = 30_000L
    const val HIDDIFY_SPEED_TEST_TRANSFER_BASE_TIMEOUT_MS = 30_000L
    const val HIDDIFY_SPEED_TEST_SLOWEST_BYTES_PER_SECOND = 262_144L
    const val HIDDIFY_SPEED_TEST_RPC_STREAM_MARGIN_MS = 8_000L

    /** Core has a separate 30s connection deadline and a 30s + size transfer deadline. */
    fun hiddifyTimeoutMillis(sizeBytes: Long): Long {
        require(sizeBytes > 0L) { "sizeBytes must be positive" }
        return HIDDIFY_SPEED_TEST_CONNECT_TIMEOUT_MS +
            HIDDIFY_SPEED_TEST_TRANSFER_BASE_TIMEOUT_MS +
            (sizeBytes / HIDDIFY_SPEED_TEST_SLOWEST_BYTES_PER_SECOND) * 1_000L
    }

    fun hiddifyResultTimeoutMillis(sizeBytes: Long): Long =
        hiddifyTimeoutMillis(sizeBytes) + HIDDIFY_SPEED_TEST_RPC_STREAM_MARGIN_MS

    /** Accept only after strictly more than half of the requested body arrived. */
    fun isPass(bytesRead: Long, targetBytes: Long): Boolean =
        targetBytes > 0L && bytesRead > targetBytes / 2L

    /** Decimal KB/s, measured over body transfer only; TTFB is reported separately. */
    fun throughputKbps(bytesRead: Long, bodyDurationMs: Long): Double? {
        if (bytesRead <= 0L || bodyDurationMs <= 0L) return null
        return bytesRead / 1000.0 / (bodyDurationMs / 1000.0)
    }
}
