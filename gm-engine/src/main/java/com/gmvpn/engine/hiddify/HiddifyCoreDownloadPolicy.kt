package com.gmvpn.engine.hiddify

/** Download sizes and execution settings shared by every GoatVPN test lane. */
object HiddifyCoreDownloadPolicy {
    const val FULL_TEST_BYTES = 512L * 1024L
    const val LIGHT_TEST_BYTES = 16L * 1024L
    const val PARALLEL = 1
    const val RESULT_TIMEOUT_MS = 15_000L

    fun sizeBytesForTestKind(kind: String): Long =
        if (kind.equals("ACTIVE_LIGHT", true) || kind.equals("REVERSE_LIGHT", true)) {
            LIGHT_TEST_BYTES
        } else {
            FULL_TEST_BYTES
        }
}
