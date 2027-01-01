package com.goatvpn.app

/** Identifies replies that may leave a remote Hiddify Core test alive or stale. */
internal object HiddifyWorkerTimeoutPolicy {
    fun requiresConfirmedTeardown(status: String, reason: String?): Boolean {
        if (!status.equals("INCONCLUSIVE", ignoreCase = true)) return false
        val value = reason.orEmpty()
        return value.startsWith("Test response timeout") ||
            value.startsWith("Previous config test is still running") ||
            value.contains("TEST_CORE_CONFIG_TIMEOUT")
    }
}
