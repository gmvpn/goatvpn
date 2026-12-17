package com.gmvpn.probe

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Small persistent crash recorder. It deliberately never records config links,
 * GitHub tokens, request bodies, or other credentials.
 */
object ProbeCrashLog {
    private const val TAG = "GMVPNProbeCrashLog"
    private const val FILE_NAME = "probe-diagnostics.log"
    private const val MAX_BYTES = 512 * 1024
    private const val KEEP_BYTES = 384 * 1024
    private val installed = AtomicBoolean(false)
    @Volatile private var appContext: Context? = null

    fun install(context: Context) {
        appContext = context.applicationContext
        if (!installed.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            recordException(
                appContext,
                "FATAL_UNCAUGHT_EXCEPTION thread=${thread.name}",
                error
            )
            try {
                previous?.uncaughtException(thread, error)
                    ?: run {
                        Process.killProcess(Process.myPid())
                        exitProcess(10)
                    }
            } catch (_: Throwable) {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
        mark(context, "CRASH_LOGGER_INSTALLED")
    }

    fun mark(context: Context?, event: String) {
        Log.i(TAG, event)
        append(context, "EVENT $event")
    }

    fun recordException(context: Context?, event: String, error: Throwable) {
        // Throwable messages can embed share links, credentials, or request URLs.
        // Persist exception classes and stack locations, never exception messages.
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
        append(context, "EXCEPTION $event\n${writer}")
        Log.e(TAG, "$event type=${error.javaClass.simpleName}")
    }

    fun readAll(context: Context): String {
        val file = File(context.applicationContext.filesDir, FILE_NAME)
        return if (file.exists()) {
            runCatching { file.readText(Charsets.UTF_8) }
                .getOrDefault("Could not read diagnostic log.")
        } else {
            "No diagnostic log has been recorded yet.\nExpected file: ${file.absolutePath}"
        }
    }

    fun readTail(context: Context, maxChars: Int = 40_000): String {
        val all = readAll(context)
        return if (all.length <= maxChars) all else
            "[Showing last $maxChars characters of probe-diagnostics.log]\n" + all.takeLast(maxChars)
    }

    fun logFilePath(context: Context): String =
        File(context.applicationContext.filesDir, FILE_NAME).absolutePath

    fun recordNativeLog(context: Context?, rawMessage: String) {
        if (rawMessage.isBlank()) return
        append(context, "SINGBOX_NATIVE " + redactSensitiveText(rawMessage).take(6000))
    }

    fun redactSensitiveText(value: String): String {
        var safe = value
        safe = safe.replace(Regex("""(?i)(vless|vmess|trojan|ss|hysteria2?)://[^\s"']+"""), "$1://[REDACTED_LINK]")
        safe = safe.replace(Regex("""(?i)("(?:uuid|password|passwd|token|secret|authorization|public[_-]?key|private[_-]?key|short[_-]?id|pbk|sid)"\s*:\s*")([^"]*)(")"""), "$1[REDACTED]$3")
        safe = safe.replace(Regex("""(?i)((?:uuid|password|passwd|token|secret|authorization|public[_-]?key|private[_-]?key|short[_-]?id|pbk|sid)\s*[:=]\s*)[^\s,;"}']+"""), "$1[REDACTED]")
        safe = safe.replace(Regex("""(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\b"""), "[REDACTED_UUID]")
        safe = safe.replace(Regex("""(?i)(pbk|sid|auth|obfs-password|password|token)=([^&\s]+)"""), "$1=[REDACTED]")
        safe = safe.replace(Regex("""(?i)Bearer\s+[A-Za-z0-9._~+/-]+=*"""), "Bearer [REDACTED]")
        return safe
    }

    private fun append(context: Context?, message: String) {
        val ctx = context?.applicationContext ?: appContext ?: return
        runCatching {
            synchronized(this) {
                val file = File(ctx.filesDir, FILE_NAME)
                if (file.exists() && file.length() > MAX_BYTES) {
                    val old = file.readBytes()
                    val tail = old.copyOfRange((old.size - KEEP_BYTES).coerceAtLeast(0), old.size)
                    file.writeBytes(tail)
                }
                val time = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US)
                    .format(Date())
                val version = runCatching {
                    ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "unknown"
                }.getOrDefault("unknown")
                val header = "$time pid=${Process.myPid()} sdk=${Build.VERSION.SDK_INT} device=${Build.MANUFACTURER}/${Build.MODEL} version=$version"
                file.appendText("$header\n$message\n\n", Charsets.UTF_8)
            }
        }.onFailure { Log.e(TAG, "Could not persist diagnostic entry", it) }
    }
}
