package com.goatvpn.app

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock

/**
 * Hysteretic live resource policy. It throttles only work that can safely wait:
 * General and Three-way. Active/Reverse recovery are never denied here.
 */
class DynamicResourcePressureController(context: Context) {
    enum class Level { NORMAL, CONSTRAINED, CRITICAL }

    data class Snapshot(
        val level: Level,
        val availableMemoryBytes: Long,
        val totalMemoryBytes: Long,
        val availableMemoryRatio: Double,
        val appPssBytes: Long,
        val heapUsedRatio: Double,
        val thermalStatus: Int,
        val processCpuRatio: Double,
        val generalConcurrency: Int,
        val idleWorkerShutdownMs: Long,
        val allowGeneral: Boolean,
        val allowThreeWay: Boolean
    )

    private val appContext = context.applicationContext
    private val activityManager =
        appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    private val powerManager =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager

    @Volatile private var currentLevel = Level.NORMAL
    private var worseningSamples = 0
    private var recoverySamples = 0
    private var lastCpuWallMs = 0L
    private var lastCpuTimeMs = 0L
    @Volatile private var cachedCpuRatio = 0.0
    @Volatile private var lastSnapshot: Snapshot? = null
    private var lastSnapshotAtMs = 0L

    fun snapshot(): Snapshot {
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            val cached = lastSnapshot
            if (cached != null && now - lastSnapshotAtMs < SNAPSHOT_CACHE_MS) return cached
        }
        val fresh = computeSnapshot()
        synchronized(this) {
            lastSnapshot = fresh
            lastSnapshotAtMs = SystemClock.elapsedRealtime()
        }
        return fresh
    }

    private fun computeSnapshot(): Snapshot {
        val memory = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(memory)
        val total = memory.totalMem.coerceAtLeast(1L)
        val available = memory.availMem.coerceAtLeast(0L)
        val ratio = available.toDouble() / total.toDouble()

        val debugMemory = Debug.MemoryInfo()
        Debug.getMemoryInfo(debugMemory)
        val pssBytes = debugMemory.totalPss.toLong() * 1024L

        val runtime = Runtime.getRuntime()
        val heapMax = runtime.maxMemory().coerceAtLeast(1L)
        val heapUsed = (runtime.totalMemory() - runtime.freeMemory()).coerceAtLeast(0L)
        val heapRatio = heapUsed.toDouble() / heapMax.toDouble()

        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        } else PowerManager.THERMAL_STATUS_NONE
        val cpuRatio = sampleProcessCpuRatio()

        val rawLevel = when {
            memory.lowMemory || available < 280L * MIB || ratio < 0.065 ||
                thermal >= PowerManager.THERMAL_STATUS_SEVERE || pssBytes > 720L * MIB ->
                Level.CRITICAL
            available < 620L * MIB || ratio < 0.145 ||
                thermal >= PowerManager.THERMAL_STATUS_MODERATE || pssBytes > 520L * MIB ||
                heapRatio > 0.86 || cpuRatio > 0.92 -> Level.CONSTRAINED
            else -> Level.NORMAL
        }

        val previous: Level
        val next: Level
        synchronized(this) {
            previous = currentLevel
            if (rawLevel.ordinal > currentLevel.ordinal) {
                worseningSamples++
                recoverySamples = 0
                if (memory.lowMemory ||
                    thermal >= PowerManager.THERMAL_STATUS_SEVERE ||
                    worseningSamples >= 2
                ) {
                    currentLevel = rawLevel
                    worseningSamples = 0
                }
            } else if (rawLevel.ordinal < currentLevel.ordinal) {
                recoverySamples++
                worseningSamples = 0
                if (recoverySamples >= 3) {
                    currentLevel = rawLevel
                    recoverySamples = 0
                }
            } else {
                worseningSamples = 0
                recoverySamples = 0
            }
            next = currentLevel
        }

        if (previous != next) {
            DiagnosticLogger.record(
                category = "RESOURCE",
                event = "DYNAMIC_RESOURCE_PRESSURE_CHANGED",
                level = if (next == Level.CRITICAL) "WARN" else "INFO",
                module = "DynamicResourcePressureController",
                fields = mapOf(
                    "previous" to previous.name, "current" to next.name,
                    "availableMemoryBytes" to available, "totalMemoryBytes" to total,
                    "availableMemoryRatio" to ratio, "appPssBytes" to pssBytes,
                    "heapUsedRatio" to heapRatio, "thermalStatus" to thermal,
                    "processCpuRatio" to cpuRatio
                )
            )
        }

        val generalConcurrency = when (next) {
            Level.NORMAL -> 2
            Level.CONSTRAINED -> 1
            Level.CRITICAL -> 0
        }
        // Do not terminate even idle Core workers as a reaction to memory
        // pressure. Their normal idle lifecycle remains unchanged.
        val idleWorkerShutdownMs = 60_000L
        // Three-way is a requested role comparison, not disposable work.
        // Pressure must not prevent its admission; the OS remains responsible
        // for unavoidable process reclamation under true system-wide exhaustion.
        val allowThreeWay = true

        return Snapshot(
            level = next, availableMemoryBytes = available, totalMemoryBytes = total,
            availableMemoryRatio = ratio, appPssBytes = pssBytes,
            heapUsedRatio = heapRatio, thermalStatus = thermal,
            processCpuRatio = cpuRatio, generalConcurrency = generalConcurrency,
            idleWorkerShutdownMs = idleWorkerShutdownMs,
            allowGeneral = next != Level.CRITICAL, allowThreeWay = allowThreeWay
        )
    }

    private fun sampleProcessCpuRatio(): Double {
        val wall = SystemClock.elapsedRealtime()
        val cpu = Process.getElapsedCpuTime()
        synchronized(this) {
            if (lastCpuWallMs == 0L) {
                lastCpuWallMs = wall
                lastCpuTimeMs = cpu
                return cachedCpuRatio
            }
            val wallDelta = wall - lastCpuWallMs
            if (wallDelta >= CPU_SAMPLE_INTERVAL_MS) {
                val cpuDelta = (cpu - lastCpuTimeMs).coerceAtLeast(0L)
                cachedCpuRatio = (cpuDelta.toDouble() /
                    (wallDelta.toDouble() *
                        Runtime.getRuntime().availableProcessors().coerceAtLeast(1)))
                    .coerceIn(0.0, 1.0)
                lastCpuWallMs = wall
                lastCpuTimeMs = cpu
            }
            return cachedCpuRatio
        }
    }

    companion object {
        private const val MIB = 1024L * 1024L
        private const val CPU_SAMPLE_INTERVAL_MS = 2_000L
        private const val SNAPSHOT_CACHE_MS = 1_000L
    }
}
