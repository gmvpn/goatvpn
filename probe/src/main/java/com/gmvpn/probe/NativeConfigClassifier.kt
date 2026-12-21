package com.gmvpn.probe

import org.json.JSONObject

/**
 * Compatibility facade over the shared native JSON classifier.
 * Keep the Probe-facing result types stable while sharing classification rules.
 */
internal object NativeConfigClassifier {
    enum class Kind { SING_BOX, XRAY }
    data class Classified(val kind: Kind, val config: JSONObject)

    fun classify(raw: String): Classified? {
        val shared = com.gmvpn.engine.NativeConfigClassifier.classify(raw) ?: return null
        val kind = when (shared.kind) {
            com.gmvpn.engine.NativeConfigClassifier.Kind.SING_BOX -> Kind.SING_BOX
            com.gmvpn.engine.NativeConfigClassifier.Kind.XRAY -> Kind.XRAY
        }
        return Classified(kind, shared.config)
    }
}
