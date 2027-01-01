package com.goatvpn.app.engine.hiddify

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

internal data class GoatHiddifySystemStats(
    val downloadSpeedBytesPerSecond: Long,
    val uploadSpeedBytesPerSecond: Long,
    val downloadDeltaBytes: Long,
    val uploadDeltaBytes: Long,
    val downloadTotalBytes: Long,
    val uploadTotalBytes: Long,
    val memoryBytes: Long,
    val goroutines: Int,
    val connectionsIn: Int,
    val connectionsOut: Int,
    val currentOutbound: String,
    val currentProfile: String,
    val rawTrafficAvailableFlag: Boolean
)

/**
 * Reads the official Hiddify Core GetSystemInfoStream, matching Hiddify Next's
 * StatsNotifier data source. Rates are bytes/second; totals and deltas are bytes.
 * This intentionally does not infer TUN counters from Core traffic.
 */
internal class GoatHiddifyTrafficMonitor(
    private val session: GoatHiddifyEngineSession,
    private val onTraffic: (GoatHiddifySystemStats) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var monitorJob: Job? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        monitorJob = scope.launch {
            var reconnectDelayMs = MIN_RECONNECT_DELAY_MS
            while (isActive && running.get()) {
                var stream: com.gmvpn.engine.hiddify.HiddifySystemInfoStream? = null
                try {
                    stream = session.openSystemInfoStream(this)
                    stream.begin()
                    var previousDownloadTotal: Long? = null
                    var previousUploadTotal: Long? = null
                    var previousSampleAt = SystemClock.elapsedRealtime()
                    var receivedSample = false
                    var receivedCount = 0

                    for (info in stream.responses) {
                        if (!running.get()) break
                        val now = SystemClock.elapsedRealtime()
                        val downloadTotal = info.downlink_total.coerceAtLeast(0L)
                        val uploadTotal = info.uplink_total.coerceAtLeast(0L)
                        val elapsedMs = (now - previousSampleAt).coerceAtLeast(1L)
                        val downloadDelta = previousDownloadTotal?.let {
                            if (downloadTotal >= it) downloadTotal - it else 0L
                        } ?: 0L
                        val uploadDelta = previousUploadTotal?.let {
                            if (uploadTotal >= it) uploadTotal - it else 0L
                        } ?: 0L

                        // SystemInfo carries Core's own instantaneous byte rates.
                        // Derive from cumulative totals only when a rate is absent.
                        val derivedDownloadRate = downloadDelta * 1_000L / elapsedMs
                        val derivedUploadRate = uploadDelta * 1_000L / elapsedMs
                        val downloadRate = info.downlink.coerceAtLeast(0L)
                            .takeIf { it > 0L } ?: derivedDownloadRate
                        val uploadRate = info.uplink.coerceAtLeast(0L)
                            .takeIf { it > 0L } ?: derivedUploadRate
                        // In the pinned Core commit used by this APK (0a0d403a),
                        // readStatus populates totals/rates while leaving the
                        // proto traffic_available flag at its default false.
                        // A live stream owned by an active VPN session is therefore
                        // authoritative; keep the raw flag diagnostic-only.
                        val rawTrafficAvailableFlag = info.traffic_available

                        receivedCount++
                        if (receivedCount > 1) reconnectDelayMs = MIN_RECONNECT_DELAY_MS
                        if (!receivedSample) {
                            Log.i(
                                TAG,
                                "HIDDIFY_SYSTEM_INFO_STREAM_READY streamAvailable=true " +
                                    "protoTrafficAvailable=$rawTrafficAvailableFlag " +
                                    "profile=${info.current_profile} outbound=${info.current_outbound} " +
                                    "downloadTotal=$downloadTotal uploadTotal=$uploadTotal"
                            )
                            receivedSample = true
                        } else if (downloadTotal < (previousDownloadTotal ?: downloadTotal) ||
                            uploadTotal < (previousUploadTotal ?: uploadTotal)
                        ) {
                            Log.w(
                                TAG,
                                "HIDDIFY_SYSTEM_INFO_TOTAL_COUNTER_RESET " +
                                    "downloadTotal=$downloadTotal uploadTotal=$uploadTotal"
                            )
                        }

                        // The live stream itself is the availability signal for
                        // this active session; do not gate valid counters on the
                        // unset traffic_available bit in the pinned Core build.
                        onTraffic(
                            GoatHiddifySystemStats(
                                downloadSpeedBytesPerSecond = downloadRate,
                                uploadSpeedBytesPerSecond = uploadRate,
                                downloadDeltaBytes = downloadDelta,
                                uploadDeltaBytes = uploadDelta,
                                downloadTotalBytes = downloadTotal,
                                uploadTotalBytes = uploadTotal,
                                memoryBytes = info.memory.coerceAtLeast(0L),
                                goroutines = info.goroutines.coerceAtLeast(0),
                                connectionsIn = info.connections_in.coerceAtLeast(0),
                                connectionsOut = info.connections_out.coerceAtLeast(0),
                                currentOutbound = info.current_outbound,
                                currentProfile = info.current_profile,
                                rawTrafficAvailableFlag = rawTrafficAvailableFlag
                            )
                        )

                        previousDownloadTotal = downloadTotal
                        previousUploadTotal = uploadTotal
                        previousSampleAt = now
                    }
                    if (running.get()) {
                        Log.w(TAG, "HIDDIFY_SYSTEM_INFO_STREAM_ENDED; reconnecting=true")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    if (running.get()) {
                        Log.w(TAG, "HIDDIFY_SYSTEM_INFO_STREAM_FAILED; reconnecting=true", error)
                    }
                } finally {
                    runCatching { stream?.cancel() }
                }
                if (running.get() && isActive) {
                    delay(reconnectDelayMs)
                    reconnectDelayMs = (reconnectDelayMs * 2L).coerceAtMost(MAX_RECONNECT_DELAY_MS)
                }
            }
        }
    }

    /** Cancel the gRPC stream and wait until its finally block has released it. */
    suspend fun stopAndJoin(timeoutMs: Long = 3_000L): Boolean {
        running.set(false)
        val job = monitorJob ?: return true
        job.cancel()
        val joined = withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            job.join()
            true
        } ?: false
        if (joined) {
            monitorJob = null
            scope.cancel()
        }
        return joined
    }

    private companion object {
        const val TAG = "GoatHiddifyTraffic"
        const val MIN_RECONNECT_DELAY_MS = 2_000L
        const val MAX_RECONNECT_DELAY_MS = 30_000L
    }
}
