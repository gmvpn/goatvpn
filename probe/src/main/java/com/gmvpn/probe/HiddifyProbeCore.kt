package com.gmvpn.probe

import android.app.ActivityManager
import com.hiddify.core.redirectStderr as coreRedirectStderr
import android.content.Context
import android.os.Build
import android.util.Log
import com.hiddify.core.CoreStoppedListener
import com.hiddify.core.SetupOptions
import com.gmvpn.engine.hiddify.HiddifyCoreSettingsRpc
import com.gmvpn.engine.hiddify.HiddifyCoreLifecycleRpc
import com.gmvpn.engine.hiddify.HiddifyGrpcEndpoint
import com.hiddify.core.api.v2.hcore.CoreStates
import com.hiddify.core.api.v2.hcore.LogLevel
import com.hiddify.core.api.v2.hcore.MessageType
import com.hiddify.core.api.v2.hcommon.ResponseCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import com.gmvpn.engine.hiddify.HiddifySettingsPayload
import com.hiddify.core.cancelStart as coreCancelStart
import com.hiddify.core.clearCoreStoppedListener
import com.hiddify.core.close as coreClose
import com.hiddify.core.setCoreStoppedListener
import com.hiddify.core.setupWithPlatform as coreSetupWithPlatform
import com.hiddify.core.parseConfig as coreParseConfig
import com.hiddify.core.setRuntimeOptions as coreSetRuntimeOptions
import java.net.InetSocketAddress
import java.net.Socket
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Probe-only Hiddify Core instance.
 *
 * The Probe app is a separate Android application/process already bound to
 * the verified physical Network. It deliberately uses Hiddify's default
 * non-TUN proxy mode (EnableTun=false) and its local mixed SOCKS/HTTP listener.
 * No VpnService or second Android VPN interface is created here.
 */
internal class HiddifyProbeCore(
    context: Context,
    private val isNetworkReady: () -> Boolean
) {
    private val app = context.applicationContext
    @Volatile private var platform: ProbeHiddifyPlatform? = null
    @Volatile private var tempDirectory: File? = null
    @Volatile private var lifecycleRpc: HiddifyCoreLifecycleRpc? = null
    @Volatile private var nativeStderrFile: File? = null

    data class Session internal constructor(
        val port: Int,
        val profileSha256: String,
        val configPath: String
    )

    companion object {
        private const val TAG = "GMVPNProbeHiddify"
        private const val MIXED_PORT = 12336
        private const val CLASH_API_PORT = 16759
        private const val MODE_GRPC_BACKGROUND_INSECURE = 4
        private val processLock = Any()
        @Volatile private var setupComplete = false
        @Volatile private var activeSession = false
        @Volatile private var poisoned = false
        @Volatile private var coreStopped = AtomicBoolean(false)
    }

    fun canRun(): Boolean = !poisoned
    fun cancelStart() { runCatching { coreCancelStart() } }

    private val stoppedListener = object : CoreStoppedListener {
        override fun onCoreStopped(messageType: Int, message: String) {
            coreStopped.set(true)
            ProbeCrashLog.mark(
                app,
                "HIDDIFY_PROBE_CORE_STOPPED messageType=$messageType message=${message.take(500)}"
            )
        }
    }

    private fun setupLocked() {
        if (setupComplete) return
        val base = File(app.filesDir, "hiddify-probe").apply { mkdirs() }
        val working = File(app.getExternalFilesDir(null) ?: app.filesDir, "hiddify-probe").apply { mkdirs() }
        val temp = File(app.cacheDir, "hiddify-probe").apply { mkdirs() }
        tempDirectory = temp
        val memory = ActivityManager.MemoryInfo().also {
            (app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
        }
        val grpcPort = HiddifyGrpcEndpoint.reserveLoopbackPort()
        val options = SetupOptions(
            basePath = base.absolutePath,
            workingDir = working.absolutePath,
            tempDir = temp.absolutePath,
            listen = HiddifyGrpcEndpoint.listenAddress(grpcPort),
            secret = "",
            debug = false,
            mode = MODE_GRPC_BACKGROUND_INSECURE,
            fixAndroidStack = Build.VERSION.SDK_INT <= 25 || Build.VERSION.SDK_INT >= 28,
            memoryLimit = memory.totalMem / 4L,
            lowMemory = (app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice ||
                memory.totalMem in 1 until (2560L shl 20),
            appVersion = "",
            appMarketingVersion = ""
        )
        // Hiddify sets these process properties before its first native Core call.
        HiddifyProbeCoreEnvironment.initialize()
        val stderrFile = File(working, "stderr.log")
        nativeStderrFile = stderrFile
        runCatching { coreRedirectStderr(stderrFile.absolutePath) }
            .onSuccess { ProbeCrashLog.mark(app, "HIDDIFY_NATIVE_STDERR_REDIRECTED file=stderr.log") }
            .onFailure {
                ProbeCrashLog.recordException(app, "HIDDIFY_NATIVE_STDERR_REDIRECT_FAILED", it)
                Log.w(TAG, "Unable to redirect Hiddify Probe Core stderr", it)
            }
        coreSetRuntimeOptions(false, MIXED_PORT, CLASH_API_PORT)
        val adapter = ProbeHiddifyPlatform(app)
        platform = adapter
        try {
            coreSetupWithPlatform(options, adapter.platform)
            val settings = HiddifySettingsPayload.proxy(
                mixedPort = MIXED_PORT,
                clashApiPort = CLASH_API_PORT,
                debug = false,
            )
            HiddifyCoreSettingsRpc.apply(options.listen, settings)
            lifecycleRpc = HiddifyCoreLifecycleRpc(options.listen)
            setCoreStoppedListener(stoppedListener)
            setupComplete = true
        } catch (error: Throwable) {
            runCatching { clearCoreStoppedListener() }
            runCatching { coreClose(MODE_GRPC_BACKGROUND_INSECURE) }
            runCatching { platform?.close() }
            platform = null
            lifecycleRpc = null
            setupComplete = false
            throw error
        }
        ProbeCrashLog.mark(
            app,
            "HIDDIFY_PROBE_SETUP_OK mode=$MODE_GRPC_BACKGROUND_INSECURE tunEnabled=false mixedPort=$MIXED_PORT processBoundToPhysicalNetwork=true"
        )
    }

    fun start(rawProfile: String): Session = synchronized(processLock) {
        require(rawProfile.isNotBlank()) { "Hiddify Probe profile is empty" }
        check(!poisoned) { "Previous Hiddify Probe Core shutdown was not confirmed" }
        check(!activeSession) { "A Hiddify Probe session is already active" }
        check(isNetworkReady()) { "Probe physical network is not ready before Hiddify start" }
        check(!isSocksReady(MIXED_PORT)) {
            "Hiddify Probe local mixed port $MIXED_PORT is already occupied"
        }

        setupLocked()
        coreStopped.set(false)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(rawProfile.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        ProbeCrashLog.mark(
            app,
            "HIDDIFY_PROBE_START_BEGIN profileSha256=$digest chars=${rawProfile.length} mixedPort=$MIXED_PORT"
        )

        val profileDirectory = File(tempDirectory ?: error("Hiddify Probe temp directory is unavailable"), "parsed-profiles")
        val configFile = File(profileDirectory, "$digest.conf")
        try {
            check(profileDirectory.isDirectory || profileDirectory.mkdirs()) {
                "Unable to create Hiddify Probe parsed-profile directory"
            }
            // Use Hiddify Next's official protected-profile Parse path. Start reads
            // the validated representation that Parse writes to configFile.
            ProbeCrashLog.mark(
                app,
                "HIDDIFY_PROBE_PROFILE_PARSE_BEGIN profileSha256=$digest inputChars=${rawProfile.length}"
            )
            val normalizedConfig = try {
                coreParseConfig(rawProfile, configFile.absolutePath, "", "", false)
            } catch (error: Throwable) {
                runCatching { configFile.delete() }
                ProbeCrashLog.recordException(
                    app,
                    "HIDDIFY_PROBE_PROFILE_PARSE_FAILED profileSha256=$digest",
                    error
                )
                throw error
            }
            check(configFile.isFile && configFile.length() > 0L) {
                "Hiddify profile parser did not persist the validated profile"
            }
            ProbeCrashLog.mark(
                app,
                "HIDDIFY_PROBE_PROFILE_PARSE_SUCCEEDED profileSha256=$digest parserResponseChars=${normalizedConfig.length}"
            )
            val startResponse = lifecycleRpc?.startBlocking(configFile.absolutePath, digest)
                ?: error("Hiddify Probe lifecycle gRPC client is unavailable")
            check(
                startResponse.message_type == MessageType.EMPTY ||
                    (startResponse.message_type == MessageType.ALREADY_STARTED &&
                        startResponse.core_state in setOf(CoreStates.STARTING, CoreStates.STARTED, CoreStates.WAITING, CoreStates.NO_AVAILABLE_PROXIES))
            ) {
                "Hiddify Probe Start rejected: ${startResponse.message_type} ${startResponse.message}"
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            while (System.nanoTime() < deadline) {
                check(isNetworkReady()) { "Probe physical network binding was lost during Hiddify start" }
                check(!coreStopped.get()) { "Hiddify Probe Core stopped during startup" }
                if (isSocksReady(MIXED_PORT)) {
                    activeSession = true
                    ProbeCrashLog.mark(
                        app,
                        "HIDDIFY_PROBE_READY profileSha256=$digest mixedPort=$MIXED_PORT tunEnabled=false"
                    )
                    return Session(MIXED_PORT, digest, configFile.absolutePath)
                }
                Thread.sleep(100L)
            }
            throw IllegalStateException("Hiddify local mixed/SOCKS listener did not become ready on $MIXED_PORT")
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(app, "HIDDIFY_PROBE_START_FAILED profileSha256=$digest", error)
            runCatching { coreCancelStart() }
            val stopOk = runCatching {
                val response = lifecycleRpc?.stopBlocking()
                    ?: error("Hiddify Probe lifecycle gRPC client is unavailable")
                check(response.message_type == MessageType.EMPTY ||
                    response.message_type == MessageType.ALREADY_STOPPED) {
                    "Hiddify Probe Stop rejected: ${response.message_type} ${response.message}"
                }
            }.isSuccess
            val listenerClosed = awaitSocksClosed(MIXED_PORT, 5L)
            val coreCloseOk = listenerClosed &&
                runCatching { coreClose(MODE_GRPC_BACKGROUND_INSECURE) }.isSuccess
            val platformCloseOk = coreCloseOk && runCatching { platform?.close() }.isSuccess
            val resourcesReleased = coreCloseOk && platformCloseOk
            if (resourcesReleased) {
                runCatching { clearCoreStoppedListener() }
                platform = null
                lifecycleRpc = null
                setupComplete = false
                tempDirectory = null
                runCatching { configFile.delete() }
            }
            poisoned = !resourcesReleased
            activeSession = false
            if (poisoned) {
                Log.e(TAG, "HIDDIFY_PROBE_START_CLEANUP_UNCONFIRMED stop=$stopOk close=$coreCloseOk listenerClosed=$listenerClosed")
            }
            throw error
        }
    }

    data class DownloadSpeedResult internal constructor(
        val outboundTag: String,
        val bytesPerSecond: Long,
        val outboundError: String?
    )

    /**
     * Runs the pinned Core's official Cloudflare DownloadTest for the currently
     * selected outbound and waits for its OutboundsInfo result. DownloadTest
     * returns immediately; the measured bytes/second arrive on the info stream.
     */
    fun downloadSpeedTest(sizeBytes: Long, timeoutMillis: Long, diagnosticId: String): DownloadSpeedResult =
        synchronized(processLock) {
            require(sizeBytes > 0L) { "Hiddify Core speed-test size must be positive" }
            require(timeoutMillis > 0L) { "Hiddify Core speed-test timeout must be positive" }
            check(activeSession && !poisoned) { "Hiddify Probe Core session is not active" }
            check(isNetworkReady()) { "Probe physical network is not ready before Core DownloadTest" }
            val rpc = lifecycleRpc ?: error("Hiddify Probe lifecycle RPC is unavailable")
            val scope = CoroutineScope(
                SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
                    // A failed diagnostic stream must never terminate the Probe process.
                    ProbeCrashLog.recordException(app, "HIDDIFY_CORE_STREAM_UNCAUGHT", error)
                }
            )
            val stream = rpc.openOutboundInfoStream(scope)
            val logStream = rpc.openLogStream(scope, LogLevel.DEBUG)
            ProbeCrashLog.mark(app, "HIDDIFY_CORE_LOG_STREAM_STARTED id=$diagnosticId level=DEBUG")
            val logCollector = scope.launch(Dispatchers.IO) {
                try {
                    logStream.begin()
                    for (entry in logStream.responses) {
                        val message = entry.message
                        if (Regex("(?i)(download|speed|cloudflare|dial|connect|tls|dns|proxy|error|timeout|handshake|test of)").containsMatchIn(message)) {
                            ProbeCrashLog.recordHiddifyCoreLog(app, entry.level.toString(), entry.type.toString(), "id=$diagnosticId phase=CORE_DOWNLOAD_TEST message=$message")
                        }
                    }
                    ProbeCrashLog.mark(app, "HIDDIFY_CORE_LOG_STREAM_CLOSED")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    ProbeCrashLog.recordException(app, "HIDDIFY_CORE_LOG_STREAM_FAILED", error)
                }
            }
            try {
                runBlocking {
                    stream.begin()
                    withTimeoutOrNull(5_000L) { stream.responses.receive() }
                        ?: error("Hiddify Core OutboundsInfo stream did not produce its initial snapshot")

                    val clearResponse = rpc.clearSpeedTestsBlocking()
                    check(clearResponse.code == ResponseCode.OK) {
                        "Hiddify Core ClearSpeedTests failed: ${clearResponse.message}"
                    }
                    val startResponse = rpc.downloadTestBlocking(tag = "", size = sizeBytes, parallel = 1)
                    check(startResponse.code == ResponseCode.OK) {
                        "Hiddify Core DownloadTest rejected: ${startResponse.message}"
                    }
                    ProbeCrashLog.mark(
                        app,
                        "HIDDIFY_CORE_DOWNLOAD_TEST_STARTED id=$diagnosticId tag=selected-proxy sizeBytes=$sizeBytes parallel=1 timeoutMs=$timeoutMillis " +
                            "rpcCode=${startResponse.code} rpcMessage=${startResponse.message.take(300)}"
                    )

                    val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
                    var lastSnapshot = ""
                    while (System.nanoTime() < deadlineNs) {
                        check(isNetworkReady()) { "Probe physical network binding was lost during Core DownloadTest" }
                        check(!coreStopped.get()) { "Hiddify Core stopped during DownloadTest" }
                        val update = withTimeoutOrNull(1_000L) { stream.responses.receive() } ?: continue
                        val groups = update.items
                        val outboundInfos = groups.flatMap { it.items }
                        // Empty tag means the proxy the Core selection uses. Match that selected
                        // leaf only; unrelated completed outbounds must never satisfy this test.
                        val selectedTags = groups.mapNotNull { it.selected?.takeIf(String::isNotBlank) }.toSet()
                        // Prefer the selector group's explicit selected tag. Only use
                        // is_selected as a fallback when the stream exposes no group selection.
                        val selectionSource = if (selectedTags.isNotEmpty()) "group.selected" else "is_selected_fallback"
                        val selectedInfos = if (selectedTags.isNotEmpty()) {
                            outboundInfos.filter { info ->
                                !info.is_group && (
                                    info.tag in selectedTags ||
                                        (info.group_selected_tag?.isNotBlank() == true && info.group_selected_tag == info.tag)
                                    )
                            }
                        } else {
                            outboundInfos.filter { info -> !info.is_group && info.is_selected }
                        }.distinctBy { it.tag }
                        val snapshot = buildString {
                            append("selectionSource=$selectionSource selectedTags=${selectedTags.joinToString(",")}")
                            append(" groups=")
                            append(groups.joinToString(";") {
                                "${it.tag}[${it.type}] selected=${it.selected}"
                            }.take(700))
                            append(" selectedOutbounds=")
                            append(selectedInfos.joinToString(";") {
                                "${it.tag}:selected=${it.is_selected}:groupSelected=${it.group_selected_tag}:" +
                                    "speed=${it.download_speed}:testing=${it.download_testing}:" +
                                    "queued=${it.download_queued}:error=${it.error.take(180)}"
                            }.take(1600))
                        }
                        if (snapshot != lastSnapshot) {
                            ProbeCrashLog.mark(app, "HIDDIFY_CORE_OUTBOUND_SNAPSHOT id=$diagnosticId elapsedMs=${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - (deadlineNs - TimeUnit.MILLISECONDS.toNanos(timeoutMillis)))} $snapshot")
                            lastSnapshot = snapshot
                        }
                        if (selectedInfos.isEmpty()) continue
                        val pending = selectedInfos.any { it.download_testing || it.download_queued }
                        val completed = selectedInfos.firstOrNull {
                            it.download_speed != 0L && !it.download_testing && !it.download_queued
                        }
                        if (completed != null && !pending) {
                            ProbeCrashLog.mark(
                                app,
                                "HIDDIFY_CORE_DOWNLOAD_TEST_FINISHED id=$diagnosticId tag=${completed.tag} selected=true " +
                                    "bytesPerSecond=${completed.download_speed} sizeBytes=$sizeBytes " +
                                    "outboundError=${completed.error.take(350)}"
                            )
                            if (completed.download_speed <= 0L) {
                                val detail = completed.error.takeIf { it.isNotBlank() }
                                    ?: "Core reported download_speed=${completed.download_speed} without an outbound error detail"
                                ProbeCrashLog.mark(
                                    app,
                                    "HIDDIFY_CORE_OUTBOUND_FAILURE tag=${completed.tag} " +
                                        "category=${ProbeFailureClassifier.classify(detail)} detail=${detail.take(350)}"
                                )
                                captureNativeStderr("download-test-failed tag=${completed.tag}")
                            }
                            return@runBlocking DownloadSpeedResult(
                                outboundTag = completed.tag,
                                bytesPerSecond = completed.download_speed,
                                outboundError = completed.error.takeIf { it.isNotBlank() }
                                    ?: if (completed.download_speed <= 0L) {
                                        "Core reported download_speed=${completed.download_speed} without an outbound error detail"
                                    } else null
                            )
                        }
                    }
                    ProbeCrashLog.mark(app, "HIDDIFY_CORE_DOWNLOAD_TEST_TIMEOUT id=$diagnosticId timeoutMs=$timeoutMillis lastSnapshot=${lastSnapshot.take(1200)}")
                    captureNativeStderr("download-test-timeout id=$diagnosticId")
                    throw java.util.concurrent.TimeoutException(
                        "Hiddify Core DownloadTest id=$diagnosticId selected outbound result was not published within " +
                            "${timeoutMillis} ms; lastSnapshot=${lastSnapshot.take(1200)}"
                    )
                }
            } catch (error: Throwable) {
                ProbeCrashLog.recordException(app, "HIDDIFY_CORE_DOWNLOAD_TEST_EXCEPTION id=$diagnosticId", error)
                captureNativeStderr("download-test-exception id=$diagnosticId type=${error.javaClass.simpleName}")
                throw error
            } finally {
                logCollector.cancel()
                logStream.cancel()
                stream.cancel()
                scope.cancel()
            }
        }

    /** Read a bounded tail of redirected native Core stderr, with secrets redacted. */
    private fun captureNativeStderr(reason: String) {
        val file = nativeStderrFile
        if (file == null || !file.isFile || file.length() == 0L) {
            ProbeCrashLog.mark(app, "HIDDIFY_NATIVE_STDERR_SNAPSHOT reason=$reason available=false")
            return
        }
        runCatching {
            val text = RandomAccessFile(file, "r").use { input ->
                val length = input.length()
                val count = minOf(length, 24L * 1024L).toInt()
                input.seek(length - count)
                val bytes = ByteArray(count)
                input.readFully(bytes)
                String(bytes, Charsets.UTF_8)
            }
            val lines = text.lineSequence().filter { it.isNotBlank() }.toList().takeLast(40)
            ProbeCrashLog.mark(app, "HIDDIFY_NATIVE_STDERR_SNAPSHOT reason=$reason file=stderr.log totalBytes=${file.length()} capturedLines=${lines.size}")
            lines.forEach { ProbeCrashLog.recordHiddifyNativeLog(app, it) }
        }.onFailure { ProbeCrashLog.recordException(app, "HIDDIFY_NATIVE_STDERR_READ_FAILED reason=$reason", it) }
    }

    fun stop(session: Session): Boolean = synchronized(processLock) {
        runCatching { coreCancelStart() }
        ProbeCrashLog.mark(
            app,
            "HIDDIFY_PROBE_STOP_BEGIN profileSha256=${session.profileSha256} mixedPort=${session.port}"
        )
        var stopCallSucceeded = false
        try {
            val response = lifecycleRpc?.stopBlocking()
                ?: error("Hiddify Probe lifecycle gRPC client is unavailable")
            check(response.message_type == MessageType.EMPTY ||
                response.message_type == MessageType.ALREADY_STOPPED) {
                "Hiddify Probe Stop rejected: ${response.message_type} ${response.message}"
            }
            stopCallSucceeded = true
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(app, "HIDDIFY_PROBE_STOP_CALL_FAILED", error)
        }

        val listenerClosed = awaitSocksClosed(session.port, 15L)
        val closeCallSucceeded = listenerClosed &&
            runCatching { coreClose(MODE_GRPC_BACKGROUND_INSECURE) }
                .onFailure { ProbeCrashLog.recordException(app, "HIDDIFY_PROBE_CLOSE_CALL_FAILED", it) }
                .isSuccess
        val platformCloseSucceeded = closeCallSucceeded && runCatching { platform?.close() }.isSuccess
        val stopped = listenerClosed && closeCallSucceeded && platformCloseSucceeded
        if (stopped) {
            runCatching { clearCoreStoppedListener() }
            platform = null
            lifecycleRpc = null
            activeSession = false
            setupComplete = false
            runCatching { File(session.configPath).delete() }
            tempDirectory = null
        }
        poisoned = !stopped
        ProbeCrashLog.mark(
            app,
            "HIDDIFY_PROBE_STOP_VERIFICATION profileSha256=${session.profileSha256} stopCall=$stopCallSucceeded closeCall=$closeCallSucceeded stopped=$stopped"
        )
        if (!stopped) Log.e(TAG, "HIDDIFY_PROBE_STOP_UNCONFIRMED port=${session.port}")
        stopped
    }

    private fun awaitSocksClosed(port: Int, timeoutSeconds: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (System.nanoTime() < deadline && isSocksReady(port)) {
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return !isSocksReady(port)
    }

    private fun isSocksReady(port: Int): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 500)
            socket.soTimeout = 500
            socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
            socket.getOutputStream().flush()
            socket.getInputStream().read() == 0x05 &&
                socket.getInputStream().read() == 0x00
        }
    } catch (_: Exception) {
        false
    }
}
