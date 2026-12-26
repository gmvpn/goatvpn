package com.goatvpn.app.engine.hiddify

import com.goatvpn.app.data.ConfigEntity

/**
 * Immutable handoff of the selected database profile to Hiddify Core.
 *
 * The profile body is deliberately kept opaque until it reaches Hiddify's
 * Hiddify Core's official hcore.Parse API. That pinned parser converts share links,
 * Xray JSON, Clash YAML and sing-box JSON into normalized sing-box JSON before
 * Start() is called. Never route it through GoatVPN's legacy renderer.
 */
internal class GoatHiddifyProfileInput private constructor(
    val configId: String,
    val protocol: String,
    val content: String,
) {
    val contentBytes: Int
        get() = content.toByteArray(Charsets.UTF_8).size

    init {
        require(configId.isNotBlank()) { "Hiddify profile id must not be blank" }
        require(protocol.isNotBlank()) { "Hiddify profile protocol must not be blank" }
        require(content.isNotBlank()) { "Hiddify profile content must not be blank" }
    }

    override fun toString(): String =
        "GoatHiddifyProfileInput(configId=$configId, protocol=$protocol, contentBytes=$contentBytes)"

    companion object {
        fun from(entity: ConfigEntity): GoatHiddifyProfileInput =
            GoatHiddifyProfileInput(
                configId = entity.id,
                protocol = entity.protocol,
                content = entity.config,
            )
    }
}
