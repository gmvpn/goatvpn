package com.goatvpn.app

import android.content.Context
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Best-effort diagnostics journal shared by the app and :xray_test processes.
 *
 * It is deliberately observational: callers never wait for disk I/O and all
 * logger failures are swallowed so diagnostics cannot change VPN decisions.
 * Each process has one writer; FileChannel.lock() coordinates writes across
 * processes. Sensitive proxy links, tokens and credentials are never stored.
 */
object DiagnosticLogger {
    private const val TAG = "GoatVPN_DIAG"
    private const val PREFS_NAME = "goatvpn_diagnostics"
    private const val SESSION_KEY = "session_id"
    private const val DIRECTORY_NAME = "diagnostics"
    private const val FILE_NAME = "events.jsonl"
    private const val MAX_FILE_BYTES = 4L * 1024L * 1024L
    private const val ROTATED_FILES = 3
    private const val MAX_QUEUE_SIZE = 4096

    private val sequence = AtomicLong(0L)
    private val droppedEvents = AtomicLong(0L)
    private val localLock = ReentrantLock()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var sessionId: String = "uninitialized"

    @Volatile
    private var processLabel: String = "unknown"

    private val writer = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(MAX_QUEUE_SIZE),
        { runnable ->
            Thread(runnable, "GoatVPN-DiagnosticsWriter").apply { isDaemon = true }
        },
        { _, _ -> droppedEvents.incrementAndGet() }
    )

    data class Event(
        val id: String,
        val timestamp: Long,
        val time: String,
        val level: String,
        val category: String,
        val event: String,
        val module: String,
        val sessionId: String,
        val process: String,
        val pid: Int,
        val thread: String,
        val message: String,
        val rawJson: String
    )

    fun recordHistoricalProcessExitInfo(context: Context, expectedProcessName: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val key = "last_exit_timestamp_" + expectedProcessName.replace(Regex("[^A-Za-z0-9_]"), "_")
            val lastRecorded = preferences.getLong(key, 0L)
            val manager = context.getSystemService(ActivityManager::class.java) ?: return@runCatching
            val exits = manager.getHistoricalProcessExitReasons(context.packageName, 0, 20)
                .orEmpty()
                .filter { it.processName == expectedProcessName && it.timestamp > lastRecorded }
                .sortedBy { it.timestamp }
            var newest = lastRecorded
            for (info in exits) {
                val traceBytes = runCatching {
                    info.traceInputStream?.use { stream ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(4096)
                        var total = 0
                        while (total < 24 * 1024) {
                            val count = stream.read(buffer, 0, minOf(buffer.size, 24 * 1024 - total))
                            if (count <= 0) break
                            output.write(buffer, 0, count)
                            total += count
                        }
                        output.toByteArray()
                    } ?: ByteArray(0)
                }.getOrDefault(ByteArray(0))
                val reasonName = when (info.reason) {
                    ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                    ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                    ApplicationExitInfo.REASON_CRASH -> "JAVA_CRASH"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE_CRASH"
                    ApplicationExitInfo.REASON_ANR -> "ANR"
                    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
                    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
                    ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                    ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
                    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
                    else -> "UNKNOWN_OR_OTHER"
                }
                val traceIsText = info.reason != ApplicationExitInfo.REASON_CRASH_NATIVE
                val traceText = if (traceIsText && traceBytes.isNotEmpty()) {
                    sanitizeXrayLogLine(String(traceBytes, Charsets.UTF_8)).take(6000)
                } else ""
                val traceDigest = if (traceBytes.isEmpty()) "" else MessageDigest.getInstance("SHA-256")
                    .digest(traceBytes).joinToString("") { "%02x".format(it) }
                record(
                    category = "PROCESS",
                    event = "ANDROID_HISTORICAL_PROCESS_EXIT",
                    level = if (info.reason in setOf(
                        ApplicationExitInfo.REASON_CRASH,
                        ApplicationExitInfo.REASON_CRASH_NATIVE,
                        ApplicationExitInfo.REASON_ANR
                    )) "ERROR" else "WARN",
                    module = "DiagnosticLogger",
                    message = info.description.orEmpty().take(2000) +
                        if (traceText.isNotBlank()) "\nTRACE_TEXT_SANITIZED:\n$traceText"
                        else if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && traceBytes.isNotEmpty())
                            "\nNATIVE_TOMBSTONE_CAPTURED_BUT_BINARY_CONTENT_OMITTED_FOR_SECRET_SAFETY"
                        else "",
                    fields = mapOf(
                        "expectedProcessName" to expectedProcessName,
                        "processName" to info.processName,
                        "pid" to info.pid,
                        "reasonCode" to info.reason,
                        "reasonName" to reasonName,
                        "status" to info.status,
                        "importance" to info.importance,
                        "pssKb" to info.pss,
                        "rssKb" to info.rss,
                        "exitTimestamp" to info.timestamp,
                        "traceAvailable" to traceBytes.isNotEmpty(),
                        "traceBytesCaptured" to traceBytes.size,
                        "traceEncoding" to if (traceBytes.isEmpty()) "NONE" else if (traceIsText) "SANITIZED_UTF8_TEXT" else "PROTOBUF_OMITTED",
                        "traceSha256" to traceDigest,
                        "traceTruncatedAtBytes" to (traceBytes.size == 24 * 1024)
                    )
                )
                newest = maxOf(newest, info.timestamp)
            }
            if (newest > lastRecorded) preferences.edit().putLong(key, newest).apply()
        }.onFailure {
            record(
                category = "PROCESS", event = "ANDROID_HISTORICAL_PROCESS_EXIT_READ_FAILED",
                level = "WARN", module = "DiagnosticLogger",
                message = it.javaClass.simpleName + ": " + it.message.orEmpty(),
                fields = mapOf("expectedProcessName" to expectedProcessName)
            )
        }
    }

    fun initialize(context: Context) {
        try {
            val application = context.applicationContext
            appContext = application
            val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            sessionId = prefs.getString(SESSION_KEY, null)
                ?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString().also {
                    prefs.edit().putString(SESSION_KEY, it).commit()
                }
            processLabel = resolveProcessName(application)
            diagnosticsDirectory(application).mkdirs()
            if (processLabel == application.packageName) {
                listOf(
                    application.packageName,
                    "${application.packageName}:singbox_engine",
                    "${application.packageName}:singbox_test",
                    "${application.packageName}:singbox_reserve",
                    "${application.packageName}:probe_xray_engine",
                    "${application.packageName}:xray_test",
                    "${application.packageName}:xray_health"
                ).forEach { expected ->
                    recordHistoricalProcessExitInfo(application, expected)
                }
            }
        } catch (_: Exception) {
            // Diagnostics must never interfere with application startup.
        }
    }

    /**
     * Starts a new visible app session. Other Android processes read the same
     * committed preference value when they initialize the logger.
     */
    fun beginSession(context: Context) {
        initialize(context)
        try {
            val nextSession = UUID.randomUUID().toString()
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(SESSION_KEY, nextSession)
                .commit()
            sessionId = nextSession
            record(
                category = "SYSTEM",
                event = "APP_SESSION_STARTED",
                module = "MainActivity",
                message = "A new diagnostic session started",
                fields = mapOf("sessionId" to nextSession)
            )
        } catch (_: Exception) {
        }
    }

    fun record(
        category: String,
        event: String,
        level: String = "INFO",
        module: String = "GoatVPN",
        message: String = "",
        fields: Map<String, Any?> = emptyMap(),
        error: Throwable? = null
    ) {
        try {
            val context = appContext ?: return
            val now = System.currentTimeMillis()
            val eventSequence = sequence.incrementAndGet()
            val currentSession = sessionId
            val currentProcess = processLabel
            val pid = Process.myPid()
            val threadName = Thread.currentThread().name
            val safeFields = sanitizeFields(fields)
            val dropped = droppedEvents.getAndSet(0L)
            val json = JSONObject().apply {
                put("id", "$pid-$currentSession-$eventSequence")
                put("timestamp", now)
                put("time", formatTime(now))
                put("uptimeMs", SystemClock.elapsedRealtime())
                put("sessionId", currentSession)
                put("process", currentProcess)
                put("pid", pid)
                put("thread", threadName)
                put("module", safeText(module))
                put("category", safeText(category).uppercase(Locale.ROOT))
                put("event", safeText(event))
                put("level", safeText(level).uppercase(Locale.ROOT))
                put("message", safeText(message))
                put("fields", safeFields)
                if (dropped > 0L) put("droppedBefore", dropped)
                if (error != null) {
                    put(
                        "error",
                        JSONObject().apply {
                            put("type", error.javaClass.name)
                            put("message", safeText(error.message.orEmpty()))
                            put(
                                "stackTrace",
                                safeText(error.stackTraceToString()).take(16_000)
                            )
                        }
                    )
                }
            }
            val line = json.toString()
            writer.execute {
                try {
                    appendLine(context, line)
                    val priority = when (level.uppercase(Locale.ROOT)) {
                        "ERROR" -> Log.ERROR
                        "WARN", "WARNING" -> Log.WARN
                        "DEBUG" -> Log.DEBUG
                        else -> Log.INFO
                    }
                    Log.println(
                        priority,
                        TAG,
                        "${safeText(event)} category=${safeText(category)} module=${safeText(module)} pid=$pid"
                    )
                } catch (_: Exception) {
                    // Disk/logcat failures are non-fatal.
                }
            }
        } catch (_: Exception) {
            // This method is intentionally non-throwing.
        }
    }

    fun error(
        category: String,
        event: String,
        module: String,
        error: Throwable,
        fields: Map<String, Any?> = emptyMap()
    ) {
        record(
            category = category,
            event = event,
            level = "ERROR",
            module = module,
            message = error.message.orEmpty(),
            fields = fields,
            error = error
        )
    }

    suspend fun loadRecent(limit: Int = 3000): List<Event> = withContext(Dispatchers.IO) {
        val context = appContext ?: return@withContext emptyList()
        runCatching {
            val lines = readLines(context, limit.coerceIn(1, 20_000))
            lines.mapNotNull(::parseEvent).sortedByDescending { it.timestamp }
        }.getOrDefault(emptyList())
    }

    suspend fun exportJsonl(maxLines: Int = 20_000): String = withContext(Dispatchers.IO) {
        val context = appContext ?: return@withContext ""
        runCatching {
            val exportedLines = ArrayList<String>()
            exportedLines.addAll(readLines(context, maxLines.coerceIn(1, 50_000)))
            appendXrayCoreLogEvents(context, exportedLines)
            exportedLines.joinToString("\n")
                .let { if (it.isEmpty()) "" else "$it\n" }
        }.getOrDefault("")
    }

    /**
     * Adds a bounded tail of the Xray core error/access logs to the exported
     * diagnostics. Destination hosts, IPs, ports and transport errors are
     * retained because they are required to diagnose routing/connectivity.
     * Credentials, UUIDs, proxy links and account identifiers are redacted.
     */
    private fun appendXrayCoreLogEvents(context: Context, output: MutableList<String>) {
        listOf(
            "xray-test-error.log" to "error",
            "xray-test-access.log" to "access",
            "xray-ip-selector-error.log" to "selector_error",
            "xray-ip-selector-access.log" to "selector_access",
            "xray-health-error.log" to "health_error",
            "xray-health-access.log" to "health_access",
            "xray-main-error.log" to "main_error",
            "xray-main-access.log" to "main_access",
            "probe-xray/error.log" to "probe_helper_error",
            "probe-xray/access.log" to "probe_helper_access"
        ).forEach { (fileName, stream) ->
            val file = File(context.filesDir, fileName)
            val exists = file.isFile
            val fileBytes = if (exists) file.length() else 0L
            val tail = if (exists) readXrayLogTail(file) else emptyList()
            val truncated = exists && fileBytes > XRAY_LOG_MAX_BYTES

            output.add(
                JSONObject().apply {
                    put("timestamp", System.currentTimeMillis())
                    put("time", formatTime(System.currentTimeMillis()))
                    put("category", "XRAY_CORE")
                    put("event", "XRAY_CORE_LOG_FILE")
                    put("level", "INFO")
                    put("module", "XrayCore")
                    put("stream", stream)
                    put("sourceFile", file.name)
                    put("exists", exists)
                    put("sizeBytes", fileBytes)
                    put("lastModified", if (exists) file.lastModified() else 0L)
                    put("tailTruncated", truncated)
                    put("includedLines", tail.size)
                }.toString()
            )

            tail.forEachIndexed { index, line ->
                val safeLine = sanitizeXrayLogLine(line)
                if (safeLine.isNotBlank()) {
                    output.add(
                        JSONObject().apply {
                            put("timestamp", System.currentTimeMillis())
                            put("category", "XRAY_CORE")
                            put("event", "XRAY_CORE_LOG_LINE")
                            put("level", if (stream.contains("error")) "WARN" else "INFO")
                            put("module", "XrayCore")
                            put("stream", stream)
                            put("sourceFile", file.name)
                            put("tailLine", index + 1)
                            put("message", safeLine.take(2000))
                        }.toString()
                    )
                }
            }
        }
    }

    private fun readXrayLogTail(file: File): List<String> {
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val length = raf.length()
                val start = (length - XRAY_LOG_MAX_BYTES).coerceAtLeast(0L)
                raf.seek(start)
                val byteCount = (length - start).toInt()
                val bytes = ByteArray(byteCount)
                raf.readFully(bytes)
                val text = String(bytes, Charsets.UTF_8)
                val lines = text.split('\n')
                (if (start > 0L) lines.drop(1) else lines)
                    .map { it.trimEnd('\r') }
                    .filter { it.isNotBlank() }
                    .takeLast(XRAY_LOG_MAX_LINES)
            }
        }.getOrDefault(emptyList())
    }

    private fun sanitizeXrayLogLine(value: String): String {
        var sanitized = safeText(value)
        sanitized = UUID_REGEX.replace(sanitized, "[REDACTED_UUID]")
        sanitized = EMAIL_REGEX.replace(sanitized, "[REDACTED_EMAIL]")
        sanitized = SENSITIVE_VALUE_REGEX.replace(sanitized, "$1$2[REDACTED]")
        sanitized = PRIVATE_KEY_REGEX.replace(sanitized, "$1[REDACTED]$2")
        return sanitized
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        val context = appContext ?: return@withContext
        // A barrier in the writer queue ensures already-enqueued events are
        // written before files are cleared.
        runCatching {
            writer.submit {
                withLockedFiles(context) {
                    diagnosticsFiles(context).forEach { file ->
                        if (file.exists()) file.delete()
                    }
                }
            }.get(10, TimeUnit.SECONDS)
        }
        record(
            category = "SYSTEM",
            event = "DIAGNOSTIC_LOGS_CLEARED",
            module = "DiagnosticLogger",
            message = "Diagnostic journal cleared by user"
        )
    }

    suspend fun storageBytes(): Long = withContext(Dispatchers.IO) {
        val context = appContext ?: return@withContext 0L
        runCatching {
            diagnosticsFiles(context).sumOf { if (it.exists()) it.length() else 0L }
        }.getOrDefault(0L)
    }

    private fun diagnosticsDirectory(context: Context): File =
        File(context.filesDir, DIRECTORY_NAME)

    private fun currentFile(context: Context): File =
        File(diagnosticsDirectory(context), FILE_NAME)

    private fun lockFile(context: Context): File =
        File(diagnosticsDirectory(context), "events.lock")

    private fun diagnosticsFiles(context: Context): List<File> {
        val directory = diagnosticsDirectory(context)
        return (ROTATED_FILES downTo 1).map { File(directory, "$FILE_NAME.$it") } +
            currentFile(context)
    }

    private fun appendLine(context: Context, line: String) {
        withLockedFiles(context) {
            val directory = diagnosticsDirectory(context)
            directory.mkdirs()
            val active = currentFile(context)
            if (active.exists() && active.length() >= MAX_FILE_BYTES) {
                rotateFiles(context)
            }
            active.appendText(line + "\n", Charsets.UTF_8)
        }
    }

    private fun rotateFiles(context: Context) {
        val directory = diagnosticsDirectory(context)
        File(directory, "$FILE_NAME.$ROTATED_FILES").delete()
        for (index in ROTATED_FILES - 1 downTo 1) {
            val source = File(directory, "$FILE_NAME.$index")
            if (source.exists()) {
                source.renameTo(File(directory, "$FILE_NAME.${index + 1}"))
            }
        }
        val active = currentFile(context)
        if (active.exists()) active.renameTo(File(directory, "$FILE_NAME.1"))
    }

    private fun readLines(context: Context, limit: Int): List<String> {
        return withLockedFiles(context) {
            val all = ArrayList<String>(limit.coerceAtMost(20_000))
            diagnosticsFiles(context).forEach { file ->
                if (file.isFile) {
                    file.useLines(Charsets.UTF_8) { sequence ->
                        sequence.forEach { line ->
                            if (line.isNotBlank()) {
                                all.add(line)
                                if (all.size > limit) all.removeAt(0)
                            }
                        }
                    }
                }
            }
            all
        }
    }

    private inline fun <T> withLockedFiles(context: Context, action: () -> T): T {
        return localLock.withLock {
            val directory = diagnosticsDirectory(context)
            directory.mkdirs()
            RandomAccessFile(lockFile(context), "rw").use { lockRaf ->
                lockRaf.channel.lock().use {
                    action()
                }
            }
        }
    }

    private const val XRAY_LOG_MAX_BYTES = 48 * 1024
    private const val XRAY_LOG_MAX_LINES = 180

    private fun parseEvent(line: String): Event? = runCatching {
        val json = JSONObject(line)
        Event(
            id = json.optString("id"),
            timestamp = json.optLong("timestamp"),
            time = json.optString("time"),
            level = json.optString("level", "INFO"),
            category = json.optString("category", "SYSTEM"),
            event = json.optString("event"),
            module = json.optString("module"),
            sessionId = json.optString("sessionId"),
            process = json.optString("process"),
            pid = json.optInt("pid"),
            thread = json.optString("thread"),
            message = json.optString("message"),
            rawJson = json.toString(2)
        )
    }.getOrNull()

    private fun sanitizeFields(fields: Map<String, Any?>): JSONObject {
        val json = JSONObject()
        fields.forEach { (key, value) ->
            val normalized = key.lowercase(Locale.ROOT)
            val sensitive = normalized in setOf(
                "token", "access_token", "authorization", "password",
                "secret", "credential", "sharelink", "share_link",
                "rawconfig", "raw_config", "config", "outboundjson",
                "outbound_json", "privatekey", "private_key"
            )
            if (sensitive) {
                json.put(key, "[REDACTED]")
            } else {
                json.put(key, sanitizeValue(value))
            }
        }
        return json
    }

    private fun sanitizeValue(value: Any?): Any? = when (value) {
        null -> JSONObject.NULL
        is String -> safeText(value).take(4000)
        is Double -> if (value.isFinite()) value else value.toString()
        is Float -> if (value.isFinite()) value else value.toString()
        is Number, is Boolean -> value
        is Map<*, *> -> {
            val safe = JSONObject()
            value.forEach { (key, item) ->
                if (key is String) safe.put(key, sanitizeValue(item))
            }
            safe
        }
        is Iterable<*> -> {
            val array = org.json.JSONArray()
            value.take(100).forEach { array.put(sanitizeValue(it)) }
            array
        }
        else -> safeText(value.toString()).take(1000)
    }

    private fun safeText(value: String): String {
        var sanitized = value
        sanitized = PROXY_LINK_REGEX.replace(sanitized, "[REDACTED_PROXY_LINK]")
        sanitized = BEARER_REGEX.replace(sanitized, "\$1[REDACTED]")
        sanitized = AUTH_HEADER_REGEX.replace(sanitized, "\$1[REDACTED]")
        return sanitized
    }

    private fun formatTime(timestamp: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(timestamp))

    private fun resolveProcessName(context: Context): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                context.getSystemService(android.app.ActivityManager::class.java)
                    ?.runningAppProcesses
                    ?.firstOrNull { it.pid == Process.myPid() }
                    ?.processName
                    ?: context.packageName
            } else {
                context.packageName
            }
        } catch (_: Exception) {
            context.packageName
        }
    }

    private val UUID_REGEX =
        Regex("(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\\b")
    private val EMAIL_REGEX =
        Regex("(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b")
    private val SENSITIVE_VALUE_REGEX =
        Regex("(?i)\\b(token|access[_-]?token|api[_-]?key|secret|password|passwd|authorization|credential|uuid|private[_-]?key)\\s*([:=])\\s*(\\\"[^\\\"]*\\\"|'[^']*'|[^\\s,;]+)")
    private val PRIVATE_KEY_REGEX =
        Regex("(?i)(-----BEGIN [^-]*PRIVATE KEY-----)[\\s\\S]*?(-----END [^-]*PRIVATE KEY-----)")

    private val PROXY_LINK_REGEX =
        Regex("(?i)\\b(?:vless|vmess|trojan|ss|hysteria2?|tuic)://[^\\s\\\"'<>]+")
    private val BEARER_REGEX = Regex("(?i)(Bearer\\s+)[A-Za-z0-9._~+/-]+=*")
    private val AUTH_HEADER_REGEX =
        Regex("(?i)(authorization\\s*[:=]\\s*)[^,;\\s]+")
}
