package com.goatvpn.app

/**
 * Classifies sing-box startup failures without confusing a bad generated
 * configuration with transport/server failures. Only an explicit native
 * config-validation rejection is eligible for an alternate-engine attempt.
 */
internal object EngineFailureClassifier {
    enum class Kind {
        STRUCTURAL_CONFIG_REJECTION,
        RUNTIME_START_FAILURE,
        RUNTIME_PROCESS_DIED,
        NETWORK_OR_DOWNLOAD_FAILURE,
        TIMEOUT_OR_CANCELLED,
        UNKNOWN
    }

    data class Classification(
        val kind: Kind,
        val fallbackEligible: Boolean,
        val evidence: String
    )

    fun classify(error: Throwable?): Classification {
        if (error == null) return Classification(Kind.UNKNOWN, false, "no-error")
        val chain = generateSequence(error) { it.cause }.take(12).toList()
        val evidence = chain.joinToString(" | ") {
            "${it.javaClass.simpleName}: ${it.message.orEmpty()}"
        }.take(2000)
        val messages = chain.map {
            (it.javaClass.simpleName + " " + it.message.orEmpty()).lowercase()
        }
        val joined = messages.joinToString(" ")
        return when {
            // A DeadObjectException means the isolated :singbox_engine Binder endpoint died.
            // It is distinct from a socket/HTTP failure; callers still gate fallback by source
            // format and protocol before attempting Xray.
            chain.any { it.javaClass.simpleName == "DeadObjectException" } ||
                joined.contains("binder has died") ||
                joined.contains("dead object") ->
                Classification(Kind.RUNTIME_PROCESS_DIED, true, evidence)
            messages.any { it.contains("singbox_structural_config_rejection") } ->
                Classification(Kind.STRUCTURAL_CONFIG_REJECTION, true, evidence)
            messages.any {
                it.contains("timeout") || it.contains("timed out") ||
                    it.contains("cancel") || it.contains("interrupted")
            } ->
                Classification(Kind.TIMEOUT_OR_CANCELLED, false, evidence)
            messages.any {
                it.contains("unknownhost") || it.contains("connectexception") ||
                    it.contains("socketexception") || it.contains("download") ||
                    it.contains("http ") || it.contains("network")
            } ->
                Classification(Kind.NETWORK_OR_DOWNLOAD_FAILURE, false, evidence)
            joined.contains("singbox_runtime_start_failure") ->
                Classification(Kind.RUNTIME_START_FAILURE, false, evidence)
            else -> Classification(Kind.UNKNOWN, false, evidence)
        }
    }
}
