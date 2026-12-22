package com.goatvpn.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import android.system.Os
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Cross-process, file-locked compatibility journal for per-config core choice.
 *
 * Only a completed proxied health + download result is stored as VERIFIED.
 * Network/server failures never change the selected engine.
 */
internal object EngineCompatibilityStore {
    private const val FILE_NAME = "engine-compatibility.json"
    private const val LOCK_NAME = "engine-compatibility.lock"
    private const val POLICY_VERSION = 2
    private val processLock = ReentrantLock()

    data class Record(
        val fingerprint: String,
        val engine: String,
        val status: String,
        val protocol: String,
        val reason: String,
        val verifiedAt: Long,
        val policyVersion: Int
    )

    fun fingerprint(rawConfig: String): String {
        val normalized = com.gmvpn.engine.SubscriptionTextNormalizer.decode(rawConfig)
            .replace("\r\n", "\n")
            .trim()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun get(context: Context, fingerprint: String): Record? = try {
        withLock(context) {
            readAll(context).optJSONObject(fingerprint)?.let { json ->
                val version = json.optInt("policyVersion", -1)
                if (version != POLICY_VERSION || json.optString("status") != "VPN_RUNTIME_VERIFIED") {
                    DiagnosticLogger.record(
                        category = "ENGINE",
                        event = "ENGINE_COMPATIBILITY_RECORD_IGNORED",
                        level = "WARN",
                        module = "EngineCompatibilityStore",
                        fields = mapOf(
                            "configFingerprint" to fingerprint,
                            "storedPolicyVersion" to version,
                            "currentPolicyVersion" to POLICY_VERSION,
                            "storedStatus" to json.optString("status")
                        )
                    )
                    null
                } else {
                    Record(
                        fingerprint = fingerprint,
                        engine = json.optString("engine"),
                        status = json.optString("status"),
                        protocol = json.optString("protocol"),
                        reason = json.optString("reason"),
                        verifiedAt = json.optLong("verifiedAt"),
                        policyVersion = version
                    ).takeIf { it.engine == "SING_BOX" || it.engine == "XRAY" }
                }
            }
        }
    } catch (error: Exception) {
        DiagnosticLogger.error(
            category = "ENGINE",
            event = "ENGINE_COMPATIBILITY_READ_FAILED",
            module = "EngineCompatibilityStore",
            error = error,
            fields = mapOf("configFingerprint" to fingerprint)
        )
        null
    }

    /**
     * A successful SOCKS/download test proves only test-runtime compatibility.
     * It must never be reused as proof that the production TUN runtime works.
     */
    fun saveVerified(
        context: Context,
        fingerprint: String,
        engine: String,
        protocol: String,
        reason: String
    ) = save(context, fingerprint, engine, protocol, reason, "TEST_VERIFIED")

    /** Called only after the production VPN runtime has actually started. */
    fun saveVpnRuntimeVerified(
        context: Context,
        fingerprint: String,
        engine: String,
        protocol: String,
        reason: String
    ) = save(context, fingerprint, engine, protocol, reason, "VPN_RUNTIME_VERIFIED")

    private fun save(
        context: Context,
        fingerprint: String,
        engine: String,
        protocol: String,
        reason: String,
        status: String
    ) {
        if (engine != "SING_BOX" && engine != "XRAY") return
        withLock(context) {
            val all = readAll(context)
            all.put(
                fingerprint,
                JSONObject()
                    .put("engine", engine)
                    .put("status", status)
                    .put("protocol", protocol)
                    .put("reason", reason.take(240))
                    .put("verifiedAt", System.currentTimeMillis())
                    .put("policyVersion", POLICY_VERSION)
            )
            val file = dataFile(context)
            val temp = File(file.parentFile, "$FILE_NAME.tmp")
            val payload = all.toString().toByteArray(Charsets.UTF_8)
            FileOutputStream(temp, false).use { output ->
                output.write(payload)
                output.flush()
                output.fd.sync()
            }
            try {
                Os.rename(temp.absolutePath, file.absolutePath)
            } catch (error: Exception) {
                temp.delete()
                throw IllegalStateException(
                    "Could not atomically replace engine compatibility journal",
                    error
                )
            }
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "ENGINE_COMPATIBILITY_PERSISTED",
                module = "EngineCompatibilityStore",
                fields = mapOf(
                    "configFingerprint" to fingerprint,
                    "engine" to engine,
                    "status" to status,
                    "policyVersion" to POLICY_VERSION,
                    "recordCount" to all.length()
                )
            )
        }
    }

    private fun readAll(context: Context): JSONObject {
        val file = dataFile(context)
        if (!file.isFile) return JSONObject()
        return try {
            JSONObject(file.readText(Charsets.UTF_8))
        } catch (error: Exception) {
            DiagnosticLogger.error(
                category = "ENGINE",
                event = "ENGINE_COMPATIBILITY_JOURNAL_CORRUPT",
                module = "EngineCompatibilityStore",
                error = error,
                fields = mapOf("fileName" to FILE_NAME)
            )
            JSONObject()
        }
    }

    private fun dataFile(context: Context) = File(context.filesDir, FILE_NAME)

    private inline fun <T> withLock(context: Context, action: () -> T): T =
        processLock.withLock {
            val lockFile = File(context.filesDir, LOCK_NAME)
            lockFile.parentFile?.mkdirs()
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use { action() }
            }
        }
}
