package com.gmvpn.probe

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Content identity helpers shared by the Probe queue contract.
 * MD5 remains only for backwards compatibility with existing queue IDs;
 * SHA-256 is the authoritative immutable-content fingerprint.
 */
internal object ProbeConfigIntegrity {
    fun sha256(value: String): String = digest("SHA-256", value)

    fun legacyMd5(value: String): String = digest("MD5", value)

    fun matches(value: String, expectedMd5: String, expectedSha256: String?): Boolean =
        legacyMd5(value) == expectedMd5 &&
            (expectedSha256 == null || sha256(value) == expectedSha256)

    private fun digest(algorithm: String, value: String): String {
        val bytes = MessageDigest.getInstance(algorithm)
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
    }
}
