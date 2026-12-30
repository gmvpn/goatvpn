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
    private val networkMetadata: () -> String = { "{}" },
    private val isNetworkReady: () -> Boolean,
    coreInstanceId: String = "main"
) {
    private val app = context.applicationContext
    private val instanceId = coreInstanceId.lowercase().replace(Regex("[^a-z0-9_-]"), "_").take(24).ifBlank { "main" }
    private val instanceSlot = when (instanceId) { "worker_1" -> 1; "worker_2" -> 2; "worker_3" -> 3; else -> 0 }
    private val mixedPort = 12336 + instanceSlot * 100
    private val clashApiPort = 16759 + instanceSlot * 100
    private val instanceDirectory = "hiddify-probe-$instanceId"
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
        private const val MODE_GRPC_BACKGROUND_INSECURE = 4
        private val processLock = Any()
        @Volatile private var setupComplete = false
        @Volatile private var activeSession = false
        @Volatile private var activeConfigPath: String? = null
        @Volatile private var activeProfileSha256: String? = null
        @Volatile private var poisoned = false
        @Volatile private var coreStopped = AtomicBoolean(false)
    }

    fun canRun(): Boolean = !poisoned

    /** Initializes Setup, the RPC server and PlatformInterface once per Probe service lifetime. */
    fun initialize() = synchronized(processLock) {
        check(!poisoned) { "Previous Hiddify Probe Core state is unverified" }
        check(isNetworkReady()) { "Probe physical network is not ready before Hiddify setup" }
        setupLocked()
        ProbeCrashLog.mark(app, "HIDDIFY_PROBE_RUNTIME_INITIALIZED setupPersistent=true activeProfile=${activeProfileSha256 ?: "none"}")
    }

    fun markPoisoned(reason: String) {
        poisoned = true
        ProbeCrashLog.mark(app, "HIDDIFY_PROBE_RUNTIME_POISONED reason=${reason.take(400)}")
    }

    fun cancelStart() { runCatching { coreCancelStart() } }

    private class ProfileRejectedException(message: String) : IllegalStateException(message)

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
        val base = File(app.filesDir, instanceDirectory).apply { mkdirs() }
        val working = File(app.getExternalFilesDir(null) ?: app.filesDir, instanceDirectory).apply { mkdirs() }
        val temp = File(app.cacheDir, instanceDirectory).apply { mkdirs() }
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
            memoryLimit = memory.totalMem / (if (instanceSlot == 0) 4L else 12L),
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
        coreSetRuntimeOptions(false, mixedPort, clashApiPort)
        val adapter = ProbeHiddifyPlatform(app)
        platform = adapter
        try {
            coreSetupWithPlatform(options, adapter.platform)
            val settings = HiddifySettingsPayload.proxy(
                mixedPort = mixedPort,
                clashApiPort = clashApiPort,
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
            "HIDDIFY_PROBE_SETUP_OK mode=$MODE_GRPC_BACKGROUND_INSECURE tunEnabled=false mixedPort=$mixedPort processBoundToPhysicalNetwork=true"
        )
    }

    fun start(rawProfile: String): Session = synchronized(processLock) {
        require(rawProfile.isNotBlank()) { "Hiddify Probe profile is empty" }
        check(!poisoned) { "Previous Hiddify Probe Core state is unverified" }
        check(isNetworkReady()) { "Probe physical network is not ready before Hiddify profile switch" }
        setupLocked()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(rawProfile.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val currentPath = activeConfigPath
        if (activeSession && activeProfileSha256 == digest && currentPath != null) {
            check(!coreStopped.get() && isSocksReady(mixedPort)) {
                poisoned = true
                "The active Hiddify profile listener is no longer healthy"
            }
            ProbeCrashLog.mark(app, "HIDDIFY_PROBE_PROFILE_REUSE profileSha256=$digest")
            return Session(mixedPort, digest, currentPath)
        }
        if (activeSession) {
            check(!coreStopped.get() && isSocksReady(mixedPort)) {
                poisoned = true
                "The active Hiddify Core runtime stopped before profile reload"
            }
        } else {
            check(!isSocksReady(mixedPort)) {
                poisoned = true
                "Hiddify Probe mixed port $mixedPort is occupied without an owned active session"
            }
        }

        val profileDirectory = File(tempDirectory ?: error("Hiddify Probe temp directory is unavailable"), "parsed-profiles")
        val candidateFile = File(profileDirectory, "$digest.conf")
        val previousPath = activeConfigPath
        val hadActiveProfile = activeSession
        try {
            check(profileDirectory.isDirectory || profileDirectory.mkdirs()) {
                "Unable to create Hiddify Probe parsed-profile directory"
            }
            val parseStartedNs = System.nanoTime()
            ProbeCrashLog.mark(app, "HIDDIFY_PROBE_PROFILE_PARSE_BEGIN profileSha256=$digest inputChars=${rawProfile.length}")
            val normalizedConfig = try {
                coreParseConfig(rawProfile, candidateFile.absolutePath, "", "", false)
            } catch (error: Throwable) {
                runCatching { candidateFile.delete() }
                ProbeCrashLog.recordException(app, "HIDDIFY_PROBE_PROFILE_PARSE_FAILED profileSha256=$digest", error)
                throw ProfileRejectedException("Hiddify profile parser rejected the candidate: ${error.message.orEmpty()}")
            }
            check(candidateFile.isFile && candidateFile.length() > 0L) {
                "Hiddify profile parser did not persist the validated profile"
            }
            val parseDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - parseStartedNs).coerceAtLeast(0L)
            ProbeCrashLog.mark(app, "HIDDIFY_PROBE_PROFILE_PARSE_SUCCEEDED profileSha256=$digest durationMs=$parseDurationMs parserResponseChars=${normalizedConfig.length} bytes=${candidateFile.length()}")

            if (!hadActiveProfile) {
                startRuntimeLocked(candidateFile.absolutePath, digest)
                ProbeCrashLog.mark(app, "HIDDIFY_PROBE_PROFILE_STARTED profileSha256=$digest mode=initial-start")
            } else {
                val rpc = lifecycleRpc ?: error("Hiddify Probe lifecycle gRPC client is unavailable")
                val reloadStartedNs = System.nanoTime()
                val reloadResponse = try {
                    rpc.hotReloadBlocking(candidateFile.absolutePath, digest)
                } catch (rpcError: Throwable) {
                    ProbeCrashLog.recordException(app, "HIDDIFY_PROBE_HOT_RELOAD_RPC_UNCERTAIN profileSha256=$digest", rpcError)
                    check(stopRuntimeKeepingSetupLocked()) {
                        poisoned = true
                        "HotReload transport failed and Core Stop could not be verified"
                    }
                    previousPath?.let { runCatching { File(it).delete() } }
                    activeConfigPath = null
                    activeProfileSha256 = null
                    startRuntimeLocked(candidateFile.absolutePath, digest)
                    ProbeCrashLog.mark(app, "HIDDIFY_PROBE_PROFILE_STARTED profileSha256=$digest mode=verified-restart-after-rpc-uncertain")
                    null
                }

                val reloadDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - reloadStartedNs).coerceAtLeast(0L)
                ProbeCrashLog.mark(app, "HIDDIFY_PROBE_HOT_RELOAD_DURATION profileSha256=$digest durationMs=$reloadDurationMs response=${reloadResponse?.message_type ?: "rpc-uncertain-restart"}")
                if (reloadResponse != null) {
                    when (reloadResponse.message_type) {
                        MessageType.EMPTY -> {
                            ProbeCrashLog.mark(app, "HIDDIFY_PROBE_HOT_RELOAD_SUCCEEDED profileSha256=$digest coreState=${reloadResponse.core_state}")
                        }
                        MessageType.HOT_RELOAD_FAILED -> {
                            ProbeCrashLog.mark(app, "HIDDIFY_PROBE_HOT_RELOAD_UNSUPPORTED profileSha256=$digest message=${reloadResponse.message.take(400)} fallback=stop-start-keep-setup")
                            check(stopRuntimeKeepingSetupLocked()) {
                                poisoned = true
                                "HotReload was rejected but the old Core runtime could not be stopped safely"
                            }
                            startRuntimeLocked(candidateFile.absolutePath, digest)
                            ProbeCrashLog.mark(app, "HIDDIFY_PROBE_PROFILE_STARTED profileSha256=$digest mode=verified-restart-fallback")
                        }
                        MessageType.ERROR_BUILDING_CONFIG, MessageType.ERROR_EXTENSION -> {
                            throw ProfileRejectedException("Hiddify Core rejected profile before applying it: ${reloadResponse.message_type} ${reloadResponse.message}")
                        }
                        else -> {
                            poisoned = true
                            throw IllegalStateException("Hiddify Core returned an unclassified HotReload response: ${reloadResponse.message_type} ${reloadResponse.message}")
                        }
                    }
                }
            }

            awaitSocksReady(mixedPort, 12L, digest)
            activeSession = true
            activeConfigPath = candidateFile.absolutePath
            activeProfileSha256 = digest
            if (previousPath != null && previousPath != candidateFile.absolutePath) runCatching { File(previousPath).delete() }
            ProbeCrashLog.mark(app, "HIDDIFY_PROBE_PROFILE_ACTIVE profileSha256=$digest mode=${if (hadActiveProfile) "hot-reload-or-fallback" else "initial-start"} mixedPort=$mixedPort")
            return Session(mixedPort, digest, candidateFile.absolutePath)
        } catch (error: ProfileRejectedException) {
            runCatching { candidateFile.delete() }
            ProbeCrashLog.recordException(app, "HIDDIFY_PROBE_PROFILE_REJECTED profileSha256=$digest", error)
            throw error
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(app, "HIDDIFY_PROBE_PROFILE_SWITCH_FAILED profileSha256=$digest", error)
            val safelyStopped = stopRuntimeKeepingSetupLocked()
            if (safelyStopped) {
                previousPath?.let { runCatching { File(it).delete() } }
                runCatching { candidateFile.delete() }
                activeConfigPath = null
                activeProfileSha256 = null
                activeSession = false
            } else {
                poisoned = true
                ProbeCrashLog.mark(app, "HIDDIFY_PROBE_PROFILE_SWITCH_UNVERIFIED profileSha256=$digest previousProfile=${activeProfileSha256 ?: "none"}")
            }
            throw error
        }
    }

    private fun startRuntimeLocked(configPath: String, digest: String) {
        check(isNetworkReady()) { "Probe physical network was lost before Hiddify Core Start" }
        coreStopped.set(false)
        val startStartedNs = System.nanoTime()
        val response = lifecycleRpc?.startBlocking(configPath, digest)
            ?: error("Hiddify Probe lifecycle gRPC client is unavailable")
        check(
            response.message_type == MessageType.EMPTY ||
                (response.message_type == MessageType.ALREADY_STARTED &&
                    response.core_state in setOf(CoreStates.STARTING, CoreStates.STARTED, CoreStates.WAITING, CoreStates.NO_AVAILABLE_PROXIES))
        ) {
            "Hiddify Probe Start rejected: ${response.message_type} ${response.message}"
        }
        awaitSocksReady(mixedPort, 12L, digest)
        val startDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startStartedNs).coerceAtLeast(0L)
        ProbeCrashLog.mark(app, "HIDDIFY_PROBE_CORE_START_DURATION profileSha256=$digest durationMs=$startDurationMs")
        activeSession = true
    }

    private fun awaitSocksReady(port: Int, timeoutSeconds: Long, digest: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (System.nanoTime() < deadline) {
            check(isNetworkReady()) { "Probe physical network binding was lost while activating profile $digest" }
            check(!coreStopped.get()) { "Hiddify Probe Core stopped while activating profile $digest" }
            if (isSocksReady(port)) return
            Thread.sleep(100L)
        }
        throw IllegalStateException("Hiddify local mixed/SOCKS listener did not become ready on $port for profile $digest")
    }

    /** Stops only the active service; Setup, RPC server and PlatformInterface remain alive. */
    private fun stopRuntimeKeepingSetupLocked(): Boolean {
        runCatching { coreCancelStart() }
        val stopCall = runCatching {
            val response = lifecycleRpc?.stopBlocking() ?: error("Hiddify Probe lifecycle gRPC client is unavailable")
            check(response.message_type == MessageType.EMPTY || response.message_type == MessageType.ALREADY_STOPPED) {
                "Hiddify Probe Stop rejected: ${response.message_type} ${response.message}"
            }
        }.onFailure { ProbeCrashLog.recordException(app, "HIDDIFY_PROBE_PROFILE_SWITCH_STOP_FAILED", it) }.isSuccess
        val listenerClosed = awaitSocksClosed(mixedPort, 15L)
        if (listenerClosed) {
            activeSession = false
            coreStopped.set(true)
        }
        ProbeCrashLog.mark(app, "HIDDIFY_PROBE_PROFILE_SWITCH_STOP stopCall=$stopCall listenerClosed=$listenerClosed")
        return listenerClosed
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
            val logStream = rpc.openLogStream(scope, LogLevel.WARNING)
            ProbeCrashLog.mark(app, "HIDDIFY_CORE_LOG_STREAM_STARTED id=$diagnosticId level=WARNING")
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

                    val initialClearResponse = rpc.clearSpeedTestsBlocking()
                    check(initialClearResponse.code == ResponseCode.OK) {
                        "Hiddify Core ClearSpeedTests failed: ${initialClearResponse.message}"
                    }
                    val startResponse = rpc.downloadTestBlocking(tag = "", size = sizeBytes, parallel = 1)
                    check(startResponse.code == ResponseCode.OK) {
                        "Hiddify Core DownloadTest rejected: ${startResponse.message}"
                    }
                    ProbeCrashLog.mark(
                        app,
                        "HIDDIFY_CORE_DOWNLOAD_TEST_STARTED id=$diagnosticId tag=selected-proxy sizeBytes=$sizeBytes parallel=1 timeoutMs=$timeoutMillis " +
                            "network=${networkMetadata()} rpcCode=${startResponse.code} rpcMessage=${startResponse.message.take(300)}"
                    )

                    val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
                    var lastSnapshot = ""
                    var lastSelectedTag: String? = null
                    while (System.nanoTime() < deadlineNs) {
                        check(isNetworkReady()) { "Probe physical network binding was lost during Core DownloadTest" }
                        check(!coreStopped.get()) { "Hiddify Core stopped during DownloadTest" }
                        val update = withTimeoutOrNull(1_000L) { stream.responses.receive() } ?: continue
                        val groups = update.items
                        // Hiddify Next's active-proxy notifier reads the first (main) group only.
                        // Do not let a completed test result from a nested/secondary selector
                        // satisfy the DownloadTest for the actual traffic path.
                        val mainGroup = groups.firstOrNull()
                        val mainItems = mainGroup?.items.orEmpty()
                        val selectedTag = mainGroup?.selected?.takeIf(String::isNotBlank)
                        val explicitSelection = if (selectedTag != null) {
                            mainItems.filter { info ->
                                !info.is_group && (
                                    info.tag == selectedTag ||
                                        (info.group_selected_tag?.isNotBlank() == true && info.group_selected_tag == info.tag)
                                    )
                            }
                        } else emptyList()
                        val markedSelection = mainItems.filter { info -> !info.is_group && info.is_selected }
                        val selectedInfos = (explicitSelection.ifEmpty { markedSelection }
                            .ifEmpty { mainItems.filter { !it.is_group } })
                            .distinctBy { it.tag }
                            .take(1)
                        lastSelectedTag = selectedInfos.firstOrNull()?.tag ?: selectedTag
                        val selectionSource = when {
                            explicitSelection.isNotEmpty() -> "main-group.selected"
                            markedSelection.isNotEmpty() -> "main-group.is_selected"
                            selectedInfos.isNotEmpty() -> "main-group.first-item-fallback"
                            else -> "main-group-empty"
                        }
                        val snapshot = buildString {
                            append("selectionSource=$selectionSource mainGroup=${mainGroup?.tag}:${mainGroup?.type} mainSelected=$selectedTag network=${networkMetadata()}")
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
                                "HIDDIFY_CORE_DOWNLOAD_TEST_FINISHED id=$diagnosticId tag=${completed.tag} selected=true selectionSource=$selectionSource " +
                                    "network=${networkMetadata()} bytesPerSecond=${completed.download_speed} sizeBytes=$sizeBytes " +
                                    "outboundError=${completed.error.take(350)}"
                            )
                            if (completed.download_speed <= 0L) {
                                val detail = completed.error.takeIf { it.isNotBlank() }
                                    ?: "Core reported download_speed=${completed.download_speed} without an outbound error detail"
                                val category = ProbeFailureClassifier.classify(detail)
                                ProbeCrashLog.mark(
                                    app,
                                    "HIDDIFY_CORE_OUTBOUND_FAILURE id=$diagnosticId tag=${completed.tag} " +
                                        "category=$category detail=${detail.take(350)}"
                                )
                                if (category == "OUTBOUND_DIAL_TIMEOUT") diagnoseOutboundEndpoint(diagnosticId, detail)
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
                    val clearResult = runCatching { rpc.clearSpeedTestsBlocking() }
                    val clearResponse = clearResult.getOrNull()
                    val clearAccepted = clearResponse?.code == ResponseCode.OK
                    var idleVerified = false
                    val cleanupDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
                    while (clearAccepted && System.nanoTime() < cleanupDeadlineNs) {
                        val cleanupUpdate = withTimeoutOrNull(500L) { stream.responses.receive() } ?: continue
                        val cleanupItems = cleanupUpdate.items.firstOrNull()?.items.orEmpty()
                        val cleanupTarget = cleanupItems.firstOrNull {
                            !it.is_group && (lastSelectedTag == null || it.tag == lastSelectedTag)
                        }
                        if (cleanupTarget != null && !cleanupTarget.download_testing && !cleanupTarget.download_queued) {
                            idleVerified = true
                            break
                        }
                    }
                    ProbeCrashLog.mark(
                        app,
                        "HIDDIFY_CORE_DOWNLOAD_TEST_TIMEOUT_CLEANUP id=$diagnosticId clearAccepted=$clearAccepted " +
                            "clearCode=${clearResponse?.code} clearMessage=${clearResponse?.message.orEmpty().take(200)} " +
                            "idleVerified=$idleVerified selectedTag=${lastSelectedTag.orEmpty()} network=${networkMetadata()}"
                    )
                    if (!idleVerified) {
                        markPoisoned("Timed-out DownloadTest could not be cleared and verified idle; Core must be recycled before another profile")
                    }
                    throw java.util.concurrent.TimeoutException(
                        "Hiddify Core DownloadTest id=$diagnosticId selected outbound result was not published within " +
                            "${timeoutMillis} ms; cleanupIdleVerified=$idleVerified; lastSnapshot=${lastSnapshot.take(1200)}"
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

    private fun diagnoseOutboundEndpoint(diagnosticId: String, detail: String) {
        val match = Regex("""dial tcp (\[[^]]+]|[^:\s]+):(\d+)""").find(detail)
        if (match == null) {
            ProbeCrashLog.mark(app, "HIDDIFY_OUTBOUND_ENDPOINT_DIAGNOSTIC id=$diagnosticId parsed=false detail=${detail.take(250)}")
            return
        }
        val host = match.groupValues[1].removePrefix("[").removeSuffix("]")
        val port = match.groupValues[2].toIntOrNull()
        if (port == null || port !in 1..65535) return
        val startedNs = System.nanoTime()
        var reachable = false
        var failure = ""
        try {
            check(isNetworkReady()) { "Physical network is not verified before endpoint diagnostic" }
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), 1_800)
                reachable = true
            }
            check(isNetworkReady()) { "Physical network changed during endpoint diagnostic" }
        } catch (error: Exception) {
            failure = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".take(250)
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
        ProbeCrashLog.mark(
            app,
            "HIDDIFY_OUTBOUND_ENDPOINT_DIAGNOSTIC id=$diagnosticId host=$host port=$port " +
                "tcpReachable=$reachable elapsedMs=$elapsedMs network=${networkMetadata()} failure=$failure"
        )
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

    fun shutdown(): Boolean = synchronized(processLock) {
        ProbeCrashLog.mark(app, "HIDDIFY_PROBE_RUNTIME_SHUTDOWN_BEGIN active=$activeSession profileSha256=${activeProfileSha256 ?: "none"} poisoned=$poisoned")
        if (!setupComplete) {
            activeSession = false
            activeConfigPath = null
            activeProfileSha256 = null
            poisoned = false
            return true
        }
        val runtimeStopped = if (activeSession || isSocksReady(mixedPort)) stopRuntimeKeepingSetupLocked() else true
        val closeCallSucceeded = runtimeStopped &&
            runCatching { coreClose(MODE_GRPC_BACKGROUND_INSECURE) }
                .onFailure { ProbeCrashLog.recordException(app, "HIDDIFY_PROBE_CLOSE_CALL_FAILED", it) }.isSuccess
        val platformCloseSucceeded = closeCallSucceeded &&
            runCatching { platform?.close() }
                .onFailure { ProbeCrashLog.recordException(app, "HIDDIFY_PROBE_PLATFORM_CLOSE_FAILED", it) }.isSuccess
        val stopped = runtimeStopped && closeCallSucceeded && platformCloseSucceeded
        if (stopped) {
            runCatching { clearCoreStoppedListener() }
            platform = null
            lifecycleRpc = null
            activeSession = false
            activeConfigPath = null
            activeProfileSha256 = null
            setupComplete = false
            tempDirectory?.let { File(it, "parsed-profiles").deleteRecursively() }
            tempDirectory = null
            coreStopped.set(false)
            poisoned = false
        } else {
            poisoned = true
        }
        ProbeCrashLog.mark(app, "HIDDIFY_PROBE_RUNTIME_SHUTDOWN_VERIFICATION runtimeStopped=$runtimeStopped closeCall=$closeCallSucceeded platformClose=$platformCloseSucceeded stopped=$stopped")
        if (!stopped) Log.e(TAG, "HIDDIFY_PROBE_RUNTIME_SHUTDOWN_UNCONFIRMED")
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
