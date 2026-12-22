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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/** Persistent rotating diagnostics; secrets and share links are always redacted. */
object ProbeCrashLog {
    private const val TAG = "GMVPNProbeCrashLog"
    private const val FILE_NAME = "probe-diagnostics.log"
    private const val MAX_FILE_BYTES = 2L * 1024L * 1024L
    private const val BACKUP_COUNT = 4
    private const val MAX_ENTRY_CHARS = 48 * 1024
    private const val MAX_EXPORT_CHARS = 250_000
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

    fun readAll(context: Context): String {
        val base = File(context.applicationContext.filesDir, FILE_NAME)
        return runCatching {
            buildString {
                for (index in BACKUP_COUNT downTo 1) {
                    val backup = File(base.parentFile, "$FILE_NAME.$index")
                    if (backup.exists()) {
                        append("\n===== OLDER LOG SEGMENT $index =====\n")
                        append(backup.readText(Charsets.UTF_8))
                    }
                }
                if (base.exists()) {
                    append("\n===== CURRENT LOG SEGMENT =====\n")
                    append(base.readText(Charsets.UTF_8))
                }
                if (isEmpty()) append("No diagnostic log has been recorded yet.\nExpected file: ${base.absolutePath}")
            }
        }.getOrDefault("Could not read diagnostic log.")
    }

    fun readTail(context: Context, maxChars: Int = MAX_EXPORT_CHARS): String {
        val all = readAll(context)
        return if (all.length <= maxChars) all else
            "[Showing last $maxChars characters across rotated Probe logs]\n" + all.takeLast(maxChars)
    }

    fun exportText(context: Context, maxChars: Int = MAX_EXPORT_CHARS): String =
        readTail(context, maxChars.coerceIn(10_000, MAX_EXPORT_CHARS))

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
                val time = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())
                val version = runCatching {
                    ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "unknown"
                }.getOrDefault("unknown")
                val runtime = Runtime.getRuntime()
                val header = "$time elapsedMs=${SystemClock.elapsedRealtime()} pid=${Process.myPid()} " +
                    "thread=${Thread.currentThread().name} sdk=${Build.VERSION.SDK_INT} os=${Build.VERSION.RELEASE} " +
                    "device=${Build.MANUFACTURER}/${Build.MODEL} version=$version " +
                    "heapUsed=${runtime.totalMemory() - runtime.freeMemory()} heapMax=${runtime.maxMemory()} " +
                    "freeDisk=${ctx.filesDir.usableSpace}"
                val safeMessage = redactSensitiveText(message).take(MAX_ENTRY_CHARS)
                val entry = "$header\n$safeMessage\n\n"
                rotateIfNeeded(file, entry.toByteArray(Charsets.UTF_8).size)
                file.appendText(entry, Charsets.UTF_8)
            }
        }.onFailure { Log.e(TAG, "Could not persist diagnostic entry", it) }
    }
}
