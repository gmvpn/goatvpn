package com.gmvpn.probe

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject
import java.util.UUID

/** Stores the replaceable, Issues-only GitHub credential and pending report encrypted at rest. */
class ProbeSecureStore(context: Context) {
    data class PendingReport(val issueNumber: Int, val batchId: String, val probeId: String, val comment: String)
    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME, Context.MODE_PRIVATE
    )

    fun saveToken(token: String) {
        require(token.isNotBlank()) { "Probe token cannot be empty" }
        prefs.edit().putString(KEY_TOKEN, encrypt(token.trim())).apply()
    }

    fun loadToken(): String? = prefs.getString(KEY_TOKEN, null)?.let { encrypted ->
        runCatching { decrypt(encrypted) }.getOrNull()
    }

    fun clearToken() {
        prefs.edit().remove(KEY_TOKEN).apply()
    }

    fun probeId(): String {
        val existing = prefs.getString(KEY_PROBE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_PROBE_ID, created).apply()
        return created
    }

    fun savePendingReport(issueNumber: Int, batchId: String, probeId: String, resultComment: String) {
        val payload = JSONObject().put("issue_number", issueNumber).put("batch_id", batchId)
            .put("probe_id", probeId).put("comment", resultComment).toString()
        check(prefs.edit().putString(KEY_PENDING_REPORT, encrypt(payload)).commit()) {
            "Could not durably checkpoint pending Probe report"
        }
    }

    fun loadPendingReportDetails(): PendingReport? {
        val encrypted = prefs.getString(KEY_PENDING_REPORT, null) ?: return null
        val raw = runCatching { decrypt(encrypted) }.getOrNull() ?: return null
        val current = runCatching {
            val json = JSONObject(raw)
            PendingReport(json.getInt("issue_number"), json.getString("batch_id"),
                json.getString("probe_id"), json.getString("comment"))
        }.getOrNull()
        if (current != null) return current

        // Migrate the previous encrypted "issue\\ncomment" format without
        // dropping a report checkpointed by an older Probe build.
        val separator = raw.indexOf('\n')
        if (separator <= 0) return null
        val issue = raw.substring(0, separator).toIntOrNull() ?: return null
        val comment = raw.substring(separator + 1)
        val marker = "GMVPN_PROBE_BATCH_RESULT "
        if (!comment.startsWith(marker)) return null
        val report = runCatching { JSONObject(comment.removePrefix(marker)) }.getOrNull() ?: return null
        val batch = report.optString("batch_id")
        val probe = report.optString("probe_id")
        if (batch.isBlank() || probe.isBlank()) return null
        val migrated = PendingReport(issue, batch, probe, comment)
        savePendingReport(issue, batch, probe, comment)
        return migrated
    }

    fun hasPendingReport(): Boolean = prefs.contains(KEY_PENDING_REPORT)

    fun clearPendingReport() {
        prefs.edit().remove(KEY_PENDING_REPORT).apply()
    }

    /** Encrypted per-config checkpoint; completed configs are never rerun after process death. */
    fun saveActiveBatch(json: String) {
        prefs.edit().putString(KEY_ACTIVE_BATCH, encrypt(json)).commit()
    }

    fun loadActiveBatch(): String? = prefs.getString(KEY_ACTIVE_BATCH, null)?.let {
        runCatching { decrypt(it) }.getOrNull()
    }

    fun clearActiveBatch() {
        prefs.edit().remove(KEY_ACTIVE_BATCH).commit()
    }

    fun setQueueEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_QUEUE_ENABLED, enabled).apply()
    }

    fun isQueueEnabled(): Boolean = prefs.getBoolean(KEY_QUEUE_ENABLED, false)

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        val packed = Base64.decode(value, Base64.NO_WRAP)
        require(packed.size > GCM_IV_BYTES) { "Invalid encrypted Probe value" }
        val iv = packed.copyOfRange(0, GCM_IV_BYTES)
        val ciphertext = packed.copyOfRange(GCM_IV_BYTES, packed.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            getOrCreateKey(),
            GCMParameterSpec(GCM_TAG_BITS, iv)
        )
        return String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "gmvpn_probe_secure"
        private const val KEY_ALIAS = "gmvpn_probe_queue_aes_v1"
        private const val KEY_TOKEN = "encrypted_github_issues_token"
        private const val KEY_PROBE_ID = "probe_device_id"
        private const val KEY_PENDING_REPORT = "encrypted_pending_probe_report"
        private const val KEY_ACTIVE_BATCH = "encrypted_active_probe_batch"
        private const val KEY_QUEUE_ENABLED = "queue_enabled"
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
    }
}
