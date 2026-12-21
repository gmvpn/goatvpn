package com.goatvpn.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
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
    private const val POLICY_VERSION = 1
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

    fun get(context: Context, fingerprint: String): Record? = runCatching {
        withLock(context) {
            readAll(context).optJSONObject(fingerprint)?.let { json ->
                val version = json.optInt("policyVersion", -1)
                if (version != POLICY_VERSION || json.optString("status") != "VERIFIED") {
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
    }.getOrNull()

    fun saveVerified(
        context: Context,
        fingerprint: String,
        engine: String,
        protocol: String,
        reason: String
    ) {
        if (engine != "SING_BOX" && engine != "XRAY") return
        withLock(context) {
            val all = readAll(context)
            all.put(
                fingerprint,
                JSONObject()
                    .put("engine", engine)
                    .put("status", "VERIFIED")
                    .put("protocol", protocol)
                    .put("reason", reason.take(240))
                    .put("verifiedAt", System.currentTimeMillis())
                    .put("policyVersion", POLICY_VERSION)
            )
            val file = dataFile(context)
            val temp = File(file.parentFile, "$FILE_NAME.tmp")
            temp.writeText(all.toString(), Charsets.UTF_8)
            if (file.exists() && !file.delete()) {
                temp.delete()
                throw IllegalStateException("Could not replace engine compatibility journal")
            }
            if (!temp.renameTo(file)) {
                temp.delete()
                throw IllegalStateException("Could not commit engine compatibility journal")
            }
        }
    }

    private fun readAll(context: Context): JSONObject {
        val file = dataFile(context)
        if (!file.isFile) return JSONObject()
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrElse { JSONObject() }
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
