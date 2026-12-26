package com.gmvpn.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.io.OutputStream
import java.io.RandomAccessFile
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/** Persistent rotating diagnostics; secrets and share links are always redacted. */
object ProbeCrashLog {
    private const val TAG = "GMVPNProbeCrashLog"
    private const val FILE_NAME = "probe-diagnostics.jsonl"
    private const val LEGACY_FILE_NAME = "probe-diagnostics.log"
    private const val MAX_FILE_BYTES = 2L * 1024L * 1024L
    private const val BACKUP_COUNT = 4
    private const val MAX_ENTRY_CHARS = 48 * 1024
    private val installed = AtomicBoolean(false)
    @Volatile private var appContext: Context? = null

    fun install(context: Context) {
        appContext = context.applicationContext
        if (!installed.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            recordException(appContext, "FATAL_UNCAUGHT_EXCEPTION thread=${thread.name}", error)
            try {
                previous?.uncaughtException(thread, error)
                    ?: run { Process.killProcess(Process.myPid()); exitProcess(10) }
            } catch (_: Throwable) {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
        mark(context, "CRASH_LOGGER_INSTALLED")
        recordEnvironment(context, "LOGGER_INSTALLED")
    }

    fun mark(context: Context?, event: String) {
        val safe = redactSensitiveText(event).take(12_000)
        Log.i(TAG, safe.take(4_000))
        append(context, "EVENT $safe")
    }

    fun recordException(context: Context?, event: String, error: Throwable) {
        // Exception messages may contain credentials or complete share URLs.
        val writer = StringWriter()
        val out = PrintWriter(writer)
        val seen = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<Throwable, Boolean>()
        )
        fun writeSafe(current: Throwable, label: String) {
            if (!seen.add(current)) return
            out.println("$label ${current.javaClass.name}")
            current.stackTrace.forEach { frame -> out.println("    at $frame") }
            current.suppressed.forEach { writeSafe(it, "Suppressed:") }
            current.cause?.let { writeSafe(it, "Caused by:") }
        }
        writeSafe(error, "EXCEPTION")
        out.flush()
        append(context, "EXCEPTION ${redactSensitiveText(event)}\n${writer}")
        Log.e(TAG, "${redactSensitiveText(event).take(500)} type=${error.javaClass.simpleName}")
    }

    /** Snapshot process-bound network, DNS, interface, routes and capabilities. */
    fun recordEnvironment(context: Context?, reason: String) {
        val ctx = context?.applicationContext ?: appContext ?: return
        val snapshot = runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val bound = cm.boundNetworkForProcess
            val active = cm.activeNetwork
            fun describe(network: android.net.Network?): String {
                if (network == null) return "none"
                val caps = cm.getNetworkCapabilities(network)
                val link = cm.getLinkProperties(network)
                val transports = mutableListOf<String>()
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) transports += "WIFI"
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) transports += "CELLULAR"
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) transports += "VPN"
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) transports += "ETHERNET"
                val dns = link?.dnsServers?.joinToString(",") { it.hostAddress ?: "?" }.orEmpty()
                val addresses = link?.linkAddresses?.joinToString(",") { it.address.hostAddress ?: "?" }.orEmpty()
                val routes = link?.routes?.joinToString(";") {
                    "${it.destination}/gw=${it.gateway?.hostAddress ?: "direct"}"
                }.orEmpty()
                return "id=$network transports=${transports.joinToString("+")} " +
                    "internet=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)} " +
                    "validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} " +
                    "notVpn=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)} " +
                    "metered=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true} " +
                    "interface=${link?.interfaceName ?: "none"} dns=[$dns] addresses=[$addresses] routes=[$routes]"
            }
            "reason=$reason active={${describe(active)}} processBound={${describe(bound)}}"
        }.getOrElse { "reason=$reason snapshotError=${it.javaClass.simpleName}" }
        mark(ctx, "NETWORK_ENVIRONMENT $snapshot")
    }

    /** Full chronological JSONL from every retained rotation; no character cap. */
    fun readAll(context: Context): String {
        val base = File(context.applicationContext.filesDir, FILE_NAME)
        return runCatching {
            buildString {
                for (index in BACKUP_COUNT downTo 1) {
                    val segment = File(base.parentFile, "$FILE_NAME.$index")
                    if (segment.exists()) append(segment.readText(Charsets.UTF_8))
                }
                if (base.exists()) append(base.readText(Charsets.UTF_8))
                if (isEmpty()) {
                    val legacy = File(base.parentFile, LEGACY_FILE_NAME)
                    if (legacy.exists() && legacy.length() > 0L) {
                        append(JSONObject().put("event", "LEGACY_LOG_IMPORTED")
                            .put("legacyFile", LEGACY_FILE_NAME)
                            .put("rawText", legacy.readText(Charsets.UTF_8)).toString()).append('\n')
                    } else append(JSONObject().put("event", "NO_DIAGNOSTICS").toString()).append('\n')
                }
            }
        }.getOrElse { JSONObject().put("event", "LOG_READ_FAILED").put("error", it.javaClass.simpleName).toString() + "\n" }
    }

    /** Bounded UI preview: reads only the end of the newest segment, never the full archive. */
    fun readTail(context: Context, maxChars: Int = 12_000): String {
        val limit = maxChars.coerceIn(1, 12_000)
        val base = File(context.applicationContext.filesDir, FILE_NAME)
        val newest = if (base.exists() && base.length() > 0L) base else File(base.parentFile, "$FILE_NAME.1")
        if (!newest.exists() || newest.length() == 0L) return JSONObject().put("event", "NO_DIAGNOSTICS").toString()
        return runCatching {
            RandomAccessFile(newest, "r").use { file ->
                val byteLimit = (limit.toLong() * 4L).coerceAtMost(file.length()).toInt()
                file.seek(file.length() - byteLimit)
                val bytes = ByteArray(byteLimit)
                file.readFully(bytes)
                val preview = String(bytes, Charsets.UTF_8).takeLast(limit)
                "[UI PREVIEW ONLY: last " + limit + " characters from " + newest.name + "; use Export full JSONL for all rotations]\n" + preview
            }
        }.getOrElse { "Could not read log preview: " + it.javaClass.simpleName }
    }

    /** Stream every rotated segment to the selected JSONL document. */
    fun writeJsonl(context: Context, output: OutputStream): Long {
        val base = File(context.applicationContext.filesDir, FILE_NAME)
        var written = 0L
        synchronized(this) {
            for (index in BACKUP_COUNT downTo 1) {
                val segment = File(base.parentFile, "$FILE_NAME.$index")
                if (segment.exists()) segment.inputStream().use { input ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) { val count = input.read(buffer); if (count < 0) break; output.write(buffer, 0, count); written += count }
                }
            }
            if (base.exists()) base.inputStream().use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) { val count = input.read(buffer); if (count < 0) break; output.write(buffer, 0, count); written += count }
            }
            if (written == 0L) {
                val bytes = readAll(context).toByteArray(Charsets.UTF_8)
                output.write(bytes)
                written = bytes.size.toLong()
            }
            output.flush()
        }
        return written
    }

    fun exportText(context: Context, maxChars: Int = Int.MAX_VALUE): String = readAll(context)

    fun logFilePath(context: Context): String {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        val rotated = (1..BACKUP_COUNT).sumOf { i ->
            File(file.parentFile, "$FILE_NAME.$i").takeIf { it.exists() }?.length() ?: 0L
        }
        return "${file.absolutePath} (current=${file.length()} bytes, rotated=$rotated bytes, max~${(BACKUP_COUNT + 1) * MAX_FILE_BYTES} bytes)"
    }

    fun recordNativeLog(context: Context?, rawMessage: String) {
        if (rawMessage.isNotBlank()) append(context, "SINGBOX_NATIVE " + redactSensitiveText(rawMessage).take(16_000))
    }

    fun recordHiddifyNativeLog(context: Context?, rawMessage: String) {
        if (rawMessage.isNotBlank()) append(context, "HIDDIFY_NATIVE " + redactSensitiveText(rawMessage).take(2_000))
    }

    fun recordHiddifyCoreLog(context: Context?, level: String, type: String, rawMessage: String) {
        if (rawMessage.isNotBlank()) {
            append(context, "HIDDIFY_CORE_LOG level=$level type=$type message=${redactSensitiveText(rawMessage).take(2_000)}")
        }
    }

    fun redactSensitiveText(value: String): String {
        var safe = value
        safe = safe.replace(Regex("""(?i)(vless|vmess|trojan|ss|hysteria2?)://[^\s"']+"""), "$1://[REDACTED_LINK]")
        safe = safe.replace(Regex("""(?i)("(?:uuid|password|passwd|token|secret|authorization|public[_-]?key|private[_-]?key|short[_-]?id|pbk|sid)"\s*:\s*")([^"]*)(")"""), "$1[REDACTED]$3")
        safe = safe.replace(Regex("""(?i)((?:uuid|password|passwd|token|secret|authorization|public[_-]?key|private[_-]?key|short[_-]?id|pbk|sid)\s*[:=]\s*)[^\s,;"}']+"""), "$1[REDACTED]")
        safe = safe.replace(Regex("""(?i)(pbk|sid|auth|obfs-password|password|token)=([^&\s]+)"""), "$1=[REDACTED]")
        safe = safe.replace(Regex("""(?i)Bearer\s+[A-Za-z0-9._~+/-]+=*"""), "Bearer [REDACTED]")
        return safe
    }

    private fun rotateIfNeeded(file: File, incomingBytes: Int) {
        if (!file.exists() || file.length() + incomingBytes <= MAX_FILE_BYTES) return
        val oldest = File(file.parentFile, "$FILE_NAME.$BACKUP_COUNT")
        if (oldest.exists()) oldest.delete()
        for (index in BACKUP_COUNT - 1 downTo 1) {
            val source = File(file.parentFile, "$FILE_NAME.$index")
            if (source.exists()) {
                val destination = File(file.parentFile, "$FILE_NAME.${index + 1}")
                if (!source.renameTo(destination)) {
                    source.copyTo(destination, overwrite = true)
                    source.delete()
                }
            }
        }
        val firstBackup = File(file.parentFile, "$FILE_NAME.1")
        if (!file.renameTo(firstBackup)) {
            file.copyTo(firstBackup, overwrite = true)
            file.delete()
        }
    }

    private fun append(context: Context?, message: String) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            synchronized(this) {
                val file = File(ctx.filesDir, FILE_NAME)
                // Preserve diagnostics created by older app versions before starting the JSONL stream.
                if (!file.exists()) {
                    val legacySegments = (4 downTo 1).map { File(ctx.filesDir, "$LEGACY_FILE_NAME.$it") } +
                        File(ctx.filesDir, LEGACY_FILE_NAME)
                    legacySegments.forEachIndexed { segmentIndex, legacy ->
                        if (legacy.exists() && legacy.length() > 0L) {
                            val raw = legacy.readText(Charsets.UTF_8)
                            val chunks = raw.chunked(32_000)
                            chunks.forEachIndexed { chunkIndex, chunk ->
                                val migrated = JSONObject()
                                    .put("event", "LEGACY_LOG_IMPORTED")
                                    .put("legacyFile", legacy.name)
                                    .put("segmentIndex", segmentIndex)
                                    .put("chunkIndex", chunkIndex)
                                    .put("chunkCount", chunks.size)
                                    .put("rawText", chunk)
                                    .toString() + "\n"
                                rotateIfNeeded(file, migrated.toByteArray(Charsets.UTF_8).size)
                                file.appendText(migrated, Charsets.UTF_8)
                            }
                        }
                    }
                }
                val time = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())
                val version = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "unknown" }.getOrDefault("unknown")
                val runtime = Runtime.getRuntime()
                val entry = JSONObject()
                    .put("timestamp", time)
                    .put("elapsedMs", SystemClock.elapsedRealtime())
                    .put("pid", Process.myPid())
                    .put("thread", Thread.currentThread().name)
                    .put("sdk", Build.VERSION.SDK_INT)
                    .put("os", Build.VERSION.RELEASE)
                    .put("device", "${Build.MANUFACTURER}/${Build.MODEL}")
                    .put("appVersion", version)
                    .put("heapUsedBytes", runtime.totalMemory() - runtime.freeMemory())
                    .put("heapMaxBytes", runtime.maxMemory())
                    .put("freeDiskBytes", ctx.filesDir.usableSpace)
                    .put("message", redactSensitiveText(message).take(MAX_ENTRY_CHARS))
                    .toString() + "\n"
                rotateIfNeeded(file, entry.toByteArray(Charsets.UTF_8).size)
                file.appendText(entry, Charsets.UTF_8)
            }
        }.onFailure { Log.e(TAG, "Could not persist diagnostic entry", it) }
    }
}
