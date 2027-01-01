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
    private val recordedExitKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val droppedEvents = AtomicLong(0L)
    private val localLock = ReentrantLock()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var sessionId: String = "uninitialized"

    @Volatile
    private var processLabel: String = "unknown"

    @Volatile
    private var buildFingerprintRecorded = false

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

    private const val MAX_NATIVE_TOMBSTONE_BYTES = 256 * 1024

    /**
     * Reads only crash-triage fields from Android's Tombstone protobuf.
     * Memory dumps, registers, open-file paths and raw protobuf bytes are
     * deliberately skipped to keep diagnostics bounded and privacy-safe.
     */
    private fun parseNativeTombstone(bytes: ByteArray): Map<String, Any?> = runCatching {
        val root = ProtoReader(bytes)
        var arch = -1L
        var tombstonePid = 0L
        var tombstoneTid = 0L
        var processName = ""
        var timestamp = ""
        var signal = emptyMap<String, Any?>()
        var abortMessage = ""
        val causes = mutableListOf<String>()
        val threads = mutableListOf<Map<String, Any?>>()
        while (!root.exhausted()) {
            val tag = root.readVarint().toInt()
            val field = tag ushr 3
            val wire = tag and 7
            when {
                field == 1 && wire == 0 -> arch = root.readVarint()
                field == 4 && wire == 2 -> timestamp = root.readString()
                field == 5 && wire == 0 -> tombstonePid = root.readVarint()
                field == 6 && wire == 0 -> tombstoneTid = root.readVarint()
                field == 9 && wire == 2 -> processName = root.readString()
                field == 10 && wire == 2 -> signal = parseTombstoneSignal(root.readBytes())
                field == 14 && wire == 2 -> abortMessage = root.readString()
                field == 15 && wire == 2 -> {
                    val cause = parseTombstoneCause(root.readBytes())
                    if (cause.isNotBlank() && causes.size < 12) causes += cause
                }
                field == 16 && wire == 2 -> {
                    val thread = parseTombstoneThreadMapEntry(root.readBytes())
                    if (thread.isNotEmpty() && threads.size < 48) threads += thread
                }
                else -> root.skip(wire)
            }
        }
        val crashedThread = threads.firstOrNull { (it["id"] as? Long) == tombstoneTid }
        mapOf(
            "architectureCode" to arch,
            "architecture" to when (arch) { 0L -> "ARM32"; 1L -> "ARM64"; 2L -> "X86"; 3L -> "X86_64"; else -> "UNKNOWN" },
            "pid" to tombstonePid,
            "tid" to tombstoneTid,
            "processName" to safeText(processName).take(160),
            "timestamp" to safeText(timestamp).take(120),
            "signalNumber" to signal["number"],
            "signalName" to signal["name"],
            "signalCode" to signal["code"],
            "signalCodeName" to signal["codeName"],
            "faultAddress" to signal["faultAddress"],
            "abortMessage" to sanitizeXrayLogLine(abortMessage).take(1200),
            "causes" to causes.map { sanitizeXrayLogLine(it).take(800) },
            "threadCountParsed" to threads.size,
            "crashedThread" to crashedThread,
            "threads" to threads
        )
    }.getOrDefault(emptyMap())

    private fun parseTombstoneSignal(bytes: ByteArray): Map<String, Any?> {
        val reader = ProtoReader(bytes)
        val result = mutableMapOf<String, Any?>()
        while (!reader.exhausted()) {
            val tag = reader.readVarint().toInt()
            val field = tag ushr 3
            val wire = tag and 7
            when {
                field == 1 && wire == 0 -> result["number"] = reader.readVarint()
                field == 2 && wire == 2 -> result["name"] = reader.readString().take(80)
                field == 3 && wire == 0 -> result["code"] = reader.readVarint()
                field == 4 && wire == 2 -> result["codeName"] = reader.readString().take(120)
                field == 9 && wire == 0 -> result["faultAddress"] = "0x" + reader.readVarint().toString(16)
                else -> reader.skip(wire)
            }
        }
        return result
    }

    private fun parseTombstoneCause(bytes: ByteArray): String {
        val reader = ProtoReader(bytes)
        var value = ""
        while (!reader.exhausted()) {
            val tag = reader.readVarint().toInt()
            val field = tag ushr 3
            val wire = tag and 7
            if (field == 1 && wire == 2) value = reader.readString() else reader.skip(wire)
        }
        return value
    }

    private fun parseTombstoneThreadMapEntry(bytes: ByteArray): Map<String, Any?> {
        val reader = ProtoReader(bytes)
        var threadBytes: ByteArray? = null
        while (!reader.exhausted()) {
            val tag = reader.readVarint().toInt()
            val field = tag ushr 3
            val wire = tag and 7
            when {
                field == 2 && wire == 2 -> threadBytes = reader.readBytes()
                else -> reader.skip(wire)
            }
        }
        val data = threadBytes ?: return emptyMap()
        val thread = ProtoReader(data)
        var id = -1L
        var name = ""
        val frames = mutableListOf<Map<String, Any?>>()
        while (!thread.exhausted()) {
            val tag = thread.readVarint().toInt()
            val field = tag ushr 3
            val wire = tag and 7
            when {
                field == 1 && wire == 0 -> id = thread.readVarint()
                field == 2 && wire == 2 -> name = thread.readString().take(160)
                field == 4 && wire == 2 -> {
                    val frame = parseTombstoneFrame(thread.readBytes())
                    if (frame.isNotEmpty() && frames.size < 32) frames += frame
                }
                else -> thread.skip(wire)
            }
        }
        return mapOf("id" to id, "name" to safeText(name), "frames" to frames)
    }

    private fun parseTombstoneFrame(bytes: ByteArray): Map<String, Any?> {
        val reader = ProtoReader(bytes)
        val frame = mutableMapOf<String, Any?>()
        while (!reader.exhausted()) {
            val tag = reader.readVarint().toInt()
            val field = tag ushr 3
            val wire = tag and 7
            when {
                field == 1 && wire == 0 -> frame["relativePc"] = "0x" + reader.readVarint().toString(16)
                field == 2 && wire == 0 -> frame["pc"] = "0x" + reader.readVarint().toString(16)
                field == 4 && wire == 2 -> frame["function"] = safeText(reader.readString()).take(240)
                field == 5 && wire == 0 -> frame["functionOffset"] = reader.readVarint()
                field == 6 && wire == 2 -> frame["library"] = safeText(reader.readString()).take(240)
                field == 8 && wire == 2 -> frame["buildId"] = reader.readString().take(96)
                else -> reader.skip(wire)
            }
        }
        return frame
    }

    private class ProtoReader(private val data: ByteArray) {
        private var position = 0
        fun exhausted(): Boolean = position >= data.size

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (shift < 64) {
                if (position >= data.size) throw IllegalArgumentException("Truncated protobuf varint")
                val value = data[position++].toInt() and 0xff
                result = result or ((value and 0x7f).toLong() shl shift)
                if ((value and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalArgumentException("Invalid protobuf varint")
        }

        fun readBytes(): ByteArray {
            val length = readVarint()
            require(length >= 0 && length <= (data.size - position).toLong()) { "Invalid protobuf length" }
            val end = position + length.toInt()
            return data.copyOfRange(position, end).also { position = end }
        }

        fun readString(): String = String(readBytes(), Charsets.UTF_8)

        fun skip(wire: Int) {
            when (wire) {
                0 -> readVarint()
                1 -> advance(8)
                2 -> readBytes()
                5 -> advance(4)
                else -> throw IllegalArgumentException("Unsupported protobuf wire type: $wire")
            }
        }

        private fun advance(count: Int) {
            require(count >= 0 && position + count <= data.size) { "Truncated protobuf field" }
            position += count
        }
    }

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
                val dedupeKey = "$expectedProcessName:${info.pid}:${info.timestamp}:${info.reason}"
                if (!recordedExitKeys.add(dedupeKey)) continue
                val traceBytes = runCatching {
                    info.traceInputStream?.use { stream ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        var total = 0
                        while (total < MAX_NATIVE_TOMBSTONE_BYTES) {
                            val count = stream.read(buffer, 0, minOf(buffer.size, MAX_NATIVE_TOMBSTONE_BYTES - total))
                            if (count <= 0) break
                            output.write(buffer, 0, count)
                            total += count
                        }
                        output.toByteArray()
                    } ?: ByteArray(0)
                }.getOrDefault(ByteArray(0))
                val nativeTombstone = if (
                    info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && traceBytes.isNotEmpty()
                ) parseNativeTombstone(traceBytes) else emptyMap()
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
                        else if (nativeTombstone.isNotEmpty())
                            "\nNATIVE_TOMBSTONE_PARSED signal=" + (nativeTombstone["signalName"] as? String).orEmpty() +
                                " abort=" + (nativeTombstone["abortMessage"] as? String).orEmpty()
                        else if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE && traceBytes.isNotEmpty())
                            "\nNATIVE_TOMBSTONE_CAPTURED_BUT_PARSE_FAILED"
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
                        "traceEncoding" to if (traceBytes.isEmpty()) "NONE" else if (traceIsText) "SANITIZED_UTF8_TEXT" else if (nativeTombstone.isNotEmpty()) "ANDROID_TOMBSTONE_PROTOBUF_PARSED" else "PROTOBUF_UNPARSED",
                        "traceSha256" to traceDigest,
                        "traceTruncatedAtBytes" to (traceBytes.size == MAX_NATIVE_TOMBSTONE_BYTES),
                        "nativeTombstone" to nativeTombstone
                    )
                )
                newest = maxOf(newest, info.timestamp)
            }
            if (newest > lastRecorded) preferences.edit().putLong(key, newest).commit()
        }.onFailure {
            record(
                category = "PROCESS", event = "ANDROID_HISTORICAL_PROCESS_EXIT_READ_FAILED",
                level = "WARN", module = "DiagnosticLogger",
                message = it.javaClass.simpleName + ": " + it.message.orEmpty(),
                fields = mapOf("expectedProcessName" to expectedProcessName)
            )
        }
    }

    /**
     * Collect libbox's own stderr/crash archive BEFORE Libbox.setup(), because
     * setup archives the previous CrashReport file and then truncates it.
     * Config snapshots are intentionally never copied into Diagnostics.
     */
    fun collectSingBoxCrashReports(context: Context, workingDirectoryName: String, source: String) {
        runCatching {
            val working = File(context.filesDir, workingDirectoryName)
            val current = File(working, "CrashReport-$source.log")
            val archiveRoot = File(working, "crash_reports")
            val archived = archiveRoot.listFiles()?.filter { it.isDirectory }
                ?.sortedByDescending { it.lastModified() }?.take(3).orEmpty()
            val candidates = buildList {
                if (current.isFile) add(current)
                archived.forEach { dir ->
                    listOf("go.log", "metadata.json").map { File(dir, it) }
                        .filter { it.isFile }.forEach(::add)
                }
            }
            record(
                category = "ENGINE",
                event = "SINGBOX_CRASH_REPORT_SCAN",
                module = "DiagnosticLogger",
                fields = mapOf(
                    "workingDirectoryExists" to working.isDirectory,
                    "currentReportExists" to current.isFile,
                    "archiveDirectoryExists" to archiveRoot.isDirectory,
                    "archiveDirectoryCount" to (archiveRoot.listFiles()?.count { it.isDirectory } ?: 0),
                    "candidateCount" to candidates.size,
                    "candidateFiles" to candidates.map { mapOf("name" to it.name, "bytes" to it.length()) }
                )
            )
            candidates.forEach { file ->
                val maxBytes = if (file.name == "metadata.json") 8 * 1024 else 32 * 1024
                val bytes = file.inputStream().use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    var total = 0
                    while (total < maxBytes) {
                        val count = input.read(buffer, 0, minOf(buffer.size, maxBytes - total))
                        if (count <= 0) break
                        output.write(buffer, 0, count)
                        total += count
                    }
                    output.toByteArray()
                }
                val raw = String(bytes, Charsets.UTF_8)
                val sanitized = sanitizeXrayLogLine(raw).take(maxBytes)
                record(
                    category = "ENGINE",
                    event = "SINGBOX_CRASH_REPORT_COLLECTED",
                    level = if (file.name == "metadata.json") "INFO" else "ERROR",
                    module = "DiagnosticLogger",
                    message = sanitized,
                    fields = mapOf(
                        "fileName" to file.name,
                        "bytesRead" to bytes.size,
                        "truncated" to (file.length() > bytes.size),
                        "sha256" to MessageDigest.getInstance("SHA-256")
                            .digest(bytes).joinToString("") { "%02x".format(it) },
                        "source" to source
                    )
                )
            }
        }.onFailure {
            record(
                category = "ENGINE",
                event = "SINGBOX_CRASH_REPORT_SCAN_FAILED",
                level = "WARN",
                module = "DiagnosticLogger",
                message = it.javaClass.simpleName + ": " + it.message.orEmpty(),
                fields = mapOf("workingDirectoryName" to workingDirectoryName, "source" to source)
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
            if (!buildFingerprintRecorded) {
                synchronized(this) {
                    if (!buildFingerprintRecorded) {
                        buildFingerprintRecorded = true
                        record(
                            category = "SYSTEM",
                            event = "APP_BUILD_FINGERPRINT",
                            module = "DiagnosticLogger",
                            fields = buildFingerprintFields()
                        )
                    }
                }
            }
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
                fields = mapOf("sessionId" to nextSession) + buildFingerprintFields()
            )
        } catch (_: Exception) {
        }
    }

    private fun buildFingerprintFields(): Map<String, Any?> = mapOf(
        "appVersionName" to BuildConfig.VERSION_NAME,
        "appVersionCode" to BuildConfig.VERSION_CODE,
        "gitCommit" to BuildConfig.GIT_COMMIT,
        "hiddifyCoreCommit" to BuildConfig.HIDDIFY_CORE_COMMIT,
        "debugBuild" to BuildConfig.DEBUG,
        "sdkInt" to Build.VERSION.SDK_INT,
        "androidBuildFingerprint" to Build.FINGERPRINT
    )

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
            appendHiddifyCoreStderrEvents(context, exportedLines)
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

    /**
     * Hiddify Core redirects its Go runtime stderr to data/stderr<mode>.log.
     * Capture the isolated test Core's log as well as the production process
     * log; native tombstones identify libhiddifycore.so but do not include the
     * Go fatal message that explains why the process aborted.
     */
    private fun appendHiddifyCoreStderrEvents(context: Context, output: MutableList<String>) {
        val workingRoot = context.getExternalFilesDir(null) ?: context.filesDir
        val candidates = listOf(
            "production" to File(workingRoot, "data/stderr0.log"),
            "full_test" to File(workingRoot, "hiddify-full-test/data/stderr0.log"),
            "production_internal" to File(context.filesDir, "data/stderr0.log"),
            "full_test_internal" to File(context.filesDir, "hiddify-full-test/data/stderr0.log")
        ).distinctBy { it.second.absolutePath }

        candidates.forEach { (source, file) ->
            val exists = file.isFile
            val bytes = if (exists) file.length() else 0L
            val tail = if (exists) readXrayLogTail(file) else emptyList()
            output.add(
                JSONObject().apply {
                    put("timestamp", System.currentTimeMillis())
                    put("time", formatTime(System.currentTimeMillis()))
                    put("category", "HIDDIFY_CORE")
                    put("event", "HIDDIFY_CORE_STDERR_FILE")
                    put("level", "INFO")
                    put("module", "HiddifyCore")
                    put("source", source)
                    put("sourceFile", file.name)
                    put("exists", exists)
                    put("sizeBytes", bytes)
                    put("lastModified", if (exists) file.lastModified() else 0L)
                    put("tailTruncated", exists && bytes > XRAY_LOG_MAX_BYTES)
                    put("includedLines", tail.size)
                }.toString()
            )
            tail.forEachIndexed { index, line ->
                val safeLine = sanitizeXrayLogLine(line)
                if (safeLine.isNotBlank()) {
                    output.add(
                        JSONObject().apply {
                            put("timestamp", System.currentTimeMillis())
                            put("category", "HIDDIFY_CORE")
                            put("event", "HIDDIFY_CORE_STDERR_LINE")
                            put("level", "ERROR")
                            put("module", "HiddifyCore")
                            put("source", source)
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
