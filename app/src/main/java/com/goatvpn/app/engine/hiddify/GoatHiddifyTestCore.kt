package com.goatvpn.app.engine.hiddify

import android.content.Context
import com.hiddify.core.redirectStderr as coreRedirectStderr
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.goatvpn.app.DiagnosticLogger
import com.goatvpn.app.BuildConfig
import com.gmvpn.engine.hiddify.HiddifyCoreSettingsRpc
import com.gmvpn.engine.hiddify.HiddifyCoreLifecycleRpc
import com.gmvpn.engine.hiddify.HiddifyCoreDownloadTestResult
import com.gmvpn.engine.hiddify.HiddifyCoreStatusStream
import com.gmvpn.engine.hiddify.HiddifyOutboundSelection
import com.gmvpn.engine.hiddify.HiddifyGrpcEndpoint
import com.hiddify.core.api.v2.hcore.CoreStates
import com.hiddify.core.api.v2.hcore.CoreInfoResponse
import com.hiddify.core.api.v2.hcore.MessageType
import com.hiddify.core.api.v2.hcommon.ResponseCode
import com.gmvpn.engine.hiddify.HiddifySettingsPayload
import com.hiddify.core.CoreStoppedListener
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
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Hiddify Core test runtime for isolated full-test and Active/Reserve health processes.
 *
 * It never creates a TUN. The process is explicitly bound to a validated
 * physical Network, and Hiddify's default non-TUN profile mode exposes the
 * local mixed/SOCKS listener on 127.0.0.1:12334.
 */
internal object GoatHiddifyTestCoreStatePolicy {
    fun isCoreRunning(state: CoreStates?): Boolean =
        state in setOf(CoreStates.STARTED, CoreStates.WAITING, CoreStates.NO_AVAILABLE_PROXIES)

    fun proxyMayBeUnavailable(state: CoreStates?): Boolean =
        state in setOf(CoreStates.WAITING, CoreStates.NO_AVAILABLE_PROXIES)

    fun officialOutboundStatus(
        requestAccepted: Boolean,
        updatedAfterRequest: Boolean,
        delayMs: Int?,
        error: String?
    ): String {
        if (!requestAccepted || !updatedAfterRequest) return "INCONCLUSIVE"
        val message = error.orEmpty().lowercase()
        if (message.isNotBlank()) {
            if (message.contains("invalid_url_test_delay") ||
                message.contains("urltest_invalid_delay") ||
                message.contains("invalid url-test delay")
            ) return "FAIL"
            val endpointOnlyFailure = listOf(
                "captive.apple.com", "eof", "timeout", "timed out",
                "deadline exceeded", "connection reset", "unexpected end"
            ).any { message.contains(it) }
            if (endpointOnlyFailure) return "INCONCLUSIVE"
            val definitiveOutboundFailure = listOf(
                "reality", "x509", "certificate", "public key", "short id",
                "server name", "bad certificate", "connection refused",
                "no available proxies", "no available outbound"
            ).any { message.contains(it) }
            if (definitiveOutboundFailure) return "FAIL"
            return "INCONCLUSIVE"
        }
        return if (HiddifyOutboundSelection.isValidUrlTestDelay(delayMs)) "PASS" else "FAIL"
    }

    fun reverseOutboundStatus(
        requestAccepted: Boolean,
        updatedAfterRequest: Boolean,
        delayMs: Int?,
        error: String?
    ): String = officialOutboundStatus(requestAccepted, updatedAfterRequest, delayMs, error)
}

internal class GoatHiddifyTestCore(
    context: Context,
    private val storageNamespace: String,
    private val mixedPort: Int,
    private val clashApiPort: Int
) {
    private val hostContext = context
    private val app = context.applicationContext
    private val connectivityManager =
        app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    @Volatile private var platform: GoatHiddifyPlatformInterface? = null
    @Volatile private var tempDirectory: File? = null
    @Volatile private var lifecycleRpc: HiddifyCoreLifecycleRpc? = null
    @Volatile private var grpcListenAddress: String? = null
    @Volatile private var statusMonitorScope: CoroutineScope? = null
    @Volatile private var statusMonitorJob: Job? = null
    @Volatile private var statusStream: HiddifyCoreStatusStream? = null
    private val statusMonitorClosing = AtomicBoolean(false)
    private val statusSequence = AtomicLong(0L)
    @Volatile private var lastCoreState: CoreStates? = null
    @Volatile private var lastCoreMessage: String = ""
    @Volatile private var currentProfileSha256: String? = null
    @Volatile private var currentConfigPath: String? = null
    @Volatile private var boundNetworkHandle: Long? = null

    data class Session internal constructor(
        val port: Int,
        val profileSha256: String,
        val configPath: String,
        val testKind: String = "GENERAL",
        val socksReady: Boolean = true
    )

    data class OfficialOutboundUrlTestResult(
        val requestAccepted: Boolean,
        val outboundTag: String?,
        val delayMs: Int?,
        val error: String?,
        val updatedAfterRequest: Boolean
    )

    private class CoreStartupTimeoutException(message: String) : IllegalStateException(message)
    private class CoreProxyReadinessTimeoutException(message: String) : IllegalStateException(message)

    companion object {
        private const val TAG = "GoatHiddifyTestCore"
        private const val MODE_GRPC_BACKGROUND_INSECURE = 4
        private val processLock = Any()
        @Volatile private var setupComplete = false
        @Volatile private var activeSession = false
        @Volatile private var poisoned = false
        @Volatile private var coreStopped = AtomicBoolean(false)
    }

    private val stoppedListener = object : CoreStoppedListener {
        override fun onCoreStopped(messageType: Int, message: String) {
            coreStopped.set(true)
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "HIDDIFY_TEST_CORE_STOPPED",
                level = "ERROR",
                module = TAG,
                message = message.take(800),
                fields = mapOf("messageType" to messageType)
            )
        }
    }

    fun canRun(): Boolean = !poisoned
    fun cancelStart() { runCatching { coreCancelStart() } }
    fun isBoundTo(network: Network): Boolean =
        connectivityManager.boundNetworkForProcess == network


    private fun setupLocked() {
        if (setupComplete) return
        // This service runs in its own Android process; initialize Go there too,
        // before any Hiddify FFI entry point is called.
        GoatHiddifyCoreEnvironment.initialize()
        val grpcPort = HiddifyGrpcEndpoint.reserveLoopbackPort()
        val options = GoatHiddifySetupOptions.create(
            context = app,
            storageNamespace = storageNamespace,
            mode = MODE_GRPC_BACKGROUND_INSECURE,
            listen = HiddifyGrpcEndpoint.listenAddress(grpcPort),
        )
        grpcListenAddress = options.listen
        tempDirectory = File(options.tempDir)
        runCatching { coreRedirectStderr(java.io.File(options.workingDir, "stderr.log").absolutePath) }
            .onFailure { Log.w(TAG, "Unable to redirect Hiddify test Core stderr", it) }
        coreSetRuntimeOptions(false, mixedPort, clashApiPort)
        val adapter = GoatHiddifyPlatformInterface(
            context = hostContext,
            preferredPhysicalNetwork = { connectivityManager.boundNetworkForProcess },
            allowTun = false
        )
        platform = adapter
        try {
            coreSetupWithPlatform(options, adapter)
            val networkSettings = GoatHiddifyNetworkSettings.load(app)
            val settings = HiddifySettingsPayload.proxy(
                mixedPort = mixedPort,
                clashApiPort = clashApiPort,
                debug = BuildConfig.DEBUG,
                ipv6Mode = networkSettings.ipv6Mode,
                remoteDnsAddress = networkSettings.remoteDnsAddress,
                remoteDnsOnly = networkSettings.remoteDnsOnly,
                remoteDnsDomainStrategy = networkSettings.remoteDnsDomainStrategy,
                directDnsAddress = networkSettings.directDnsAddress,
                directDnsDomainStrategy = networkSettings.directDnsDomainStrategy,
                enableFakeDns = networkSettings.enableFakeDns,
            )
            HiddifyCoreSettingsRpc.apply(options.listen, settings)
            lifecycleRpc = HiddifyCoreLifecycleRpc(options.listen)
            setCoreStoppedListener(stoppedListener)
            startStatusMonitorLocked(lifecycleRpc!!)
            setupComplete = true
        } catch (error: Throwable) {
            val monitorStopped = stopStatusMonitorLocked()
            runCatching { clearCoreStoppedListener() }
            val coreCloseOk = runCatching { coreClose(MODE_GRPC_BACKGROUND_INSECURE) }.isSuccess
            val platformCloseOk = coreCloseOk && runCatching { platform?.close() }.isSuccess
            platform = null
            lifecycleRpc = null
            grpcListenAddress = null
            setupComplete = false
            poisoned = !(monitorStopped && coreCloseOk && platformCloseOk)
            if (poisoned) {
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = "HIDDIFY_TEST_SETUP_CLEANUP_UNCONFIRMED",
                    level = "ERROR",
                    module = TAG,
                    fields = mapOf("statusMonitorStopped" to monitorStopped,
                        "coreCloseConfirmed" to coreCloseOk,
                        "platformCloseConfirmed" to platformCloseOk)
                )
            }
            throw error
        }
    }

    private fun applyCurrentNetworkSettingsLocked() {
        val listen = grpcListenAddress ?: error("Hiddify test Core gRPC endpoint is unavailable")
        val networkSettings = GoatHiddifyNetworkSettings.load(app)
        val settings = HiddifySettingsPayload.proxy(
            mixedPort = mixedPort,
            clashApiPort = clashApiPort,
            debug = BuildConfig.DEBUG,
            ipv6Mode = networkSettings.ipv6Mode,
            remoteDnsAddress = networkSettings.remoteDnsAddress,
            remoteDnsOnly = networkSettings.remoteDnsOnly,
            remoteDnsDomainStrategy = networkSettings.remoteDnsDomainStrategy,
            directDnsAddress = networkSettings.directDnsAddress,
            directDnsDomainStrategy = networkSettings.directDnsDomainStrategy,
            enableFakeDns = networkSettings.enableFakeDns,
        )
        HiddifyCoreSettingsRpc.apply(listen, settings)
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "HIDDIFY_TEST_CORE_NETWORK_SETTINGS_REFRESHED",
            module = TAG,
            fields = mapOf(
                "ipv6Mode" to networkSettings.ipv6Mode,
                "remoteDnsOnly" to networkSettings.remoteDnsOnly,
                "fakeDns" to networkSettings.enableFakeDns
            )
        )
    }

    private fun startStatusMonitorLocked(rpc: HiddifyCoreLifecycleRpc) {
        check(stopStatusMonitorLocked()) {
            "Previous Hiddify CoreInfoListener did not terminate; refusing to attach a second stream"
        }
        statusMonitorClosing.set(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val firstStatus = CompletableDeferred<Unit>()
        statusMonitorScope = scope
        statusMonitorJob = scope.launch {
            // CoreInfoListener is a long-lived server stream. A transport ending
            // while the Core remains alive is recoverable; reconnect with bounded
            // backoff, but never treat an intentional shutdown as a transport fault.
            var reconnectDelayMs = 500L
            var reconnectAttempt = 0
            while (isActive && !statusMonitorClosing.get()) {
                var stream: HiddifyCoreStatusStream? = null
                try {
                    val currentStream = rpc.openStatusStream(scope)
                    stream = currentStream
                    statusStream = currentStream
                    currentStream.begin()
                    for (info in currentStream.responses) {
                        if (statusMonitorClosing.get()) break
                        lastCoreState = info.core_state
                        lastCoreMessage = info.message
                        val sequence = statusSequence.incrementAndGet()
                        reconnectAttempt = 0
                        reconnectDelayMs = 500L
                        DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_CORE_STATUS",
                            module = TAG, fields = mapOf("coreState" to info.core_state.name,
                                "messageType" to info.message_type.name, "message" to info.message.take(500),
                                "statusSequence" to sequence))
                        firstStatus.complete(Unit)
                    }
                    if (!statusMonitorClosing.get() && isActive) {
                        DiagnosticLogger.record(category = "ENGINE",
                            event = "HIDDIFY_TEST_STATUS_STREAM_ENDED_RECONNECTING",
                            level = "WARN", module = TAG,
                            fields = mapOf("lastCoreState" to lastCoreState?.name,
                                "statusSequence" to statusSequence.get()))
                    }
                } catch (error: Throwable) {
                    if (statusMonitorClosing.get() || !isActive ||
                        error is java.util.concurrent.CancellationException) break
                    DiagnosticLogger.record(category = "ENGINE",
                        event = "HIDDIFY_TEST_STATUS_MONITOR_RECONNECTING",
                        level = "WARN", module = TAG,
                        message = (error.message ?: error.javaClass.simpleName).take(500),
                        fields = mapOf("lastCoreState" to lastCoreState?.name,
                            "statusSequence" to statusSequence.get(),
                            "reconnectAttempt" to (reconnectAttempt + 1),
                            "retryDelayMs" to reconnectDelayMs))
                } finally {
                    runCatching { stream?.cancel() }
                    if (statusStream === stream) statusStream = null
                }
                if (!statusMonitorClosing.get() && isActive) {
                    delay(reconnectDelayMs)
                    reconnectAttempt++
                    reconnectDelayMs = (reconnectDelayMs * 2L).coerceAtMost(5_000L)
                }
            }
            if (!firstStatus.isCompleted) {
                firstStatus.completeExceptionally(
                    IllegalStateException("CoreInfoListener closed before initial status"))
            }
        }
        try {
            runBlocking(Dispatchers.IO) { withTimeout(5_000L) { firstStatus.await() } }
            DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_STATUS_MONITOR_ATTACHED",
                module = TAG, fields = mapOf("initialCoreState" to lastCoreState?.name,
                    "statusSequence" to statusSequence.get()))
        } catch (error: Throwable) {
            stopStatusMonitorLocked()
            throw IllegalStateException("Unable to attach Hiddify CoreInfoListener before Start", error)
        }
    }

    /**
     * Cancel and join the status-stream owner before touching native Core state.
     * Calling cancel() alone is asynchronous and previously allowed Stop/Close or
     * a new Setup to race the old HTTP/2 stream teardown.
     */
    private fun stopStatusMonitorLocked(): Boolean {
        statusMonitorClosing.set(true)
        val stream = statusStream
        val job = statusMonitorJob
        val scope = statusMonitorScope
        runCatching { stream?.cancel() }
        job?.cancel()
        scope?.cancel()
        val joined = if (job == null) true else runCatching {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(3_000L) {
                    job.join()
                    true
                } ?: false
            }
        }.getOrDefault(false)
        if (joined) {
            if (statusStream === stream) statusStream = null
            statusMonitorJob = null
            statusMonitorScope = null
        } else {
            poisoned = true
        }
        DiagnosticLogger.record(
            category = "ENGINE",
            event = if (joined) "HIDDIFY_TEST_STATUS_MONITOR_STOPPED" else "HIDDIFY_TEST_STATUS_MONITOR_STOP_TIMEOUT",
            level = if (joined) "INFO" else "ERROR",
            module = TAG,
            fields = mapOf("hadStream" to (stream != null), "hadJob" to (job != null),
                "joined" to joined, "timeoutMs" to 3_000L)
        )
        return joined
    }

    private fun recordLifecycleResponse(event: String, response: CoreInfoResponse, digest: String, testKind: String) {
        DiagnosticLogger.record(category = "ENGINE", event = event, module = TAG,
            fields = mapOf("profileSha256" to digest, "testKind" to testKind,
                "messageType" to response.message_type.name, "coreState" to response.core_state.name,
                "message" to response.message.take(800), "statusSequence" to statusSequence.get(),
                "lastObservedCoreState" to lastCoreState?.name))
    }

    fun start(rawProfile: String, network: Network, testKind: String = "GENERAL"): Session = synchronized(processLock) {
        require(rawProfile.isNotBlank()) { "Hiddify test profile is empty" }
        check(!poisoned) { "Previous Hiddify test Core shutdown is unconfirmed" }
        check(!activeSession) { "A Hiddify test session is already active" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(rawProfile.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        // Status-channel failures are infrastructure failures, not candidate verdicts.
        val previouslyBound = connectivityManager.boundNetworkForProcess
        if (setupComplete && (previouslyBound != network || coreStopped.get())) {
            DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_CORE_REBIND_OR_RECOVERY_REQUIRED",
                level = "WARN", module = TAG, fields = mapOf("previousNetworkHandle" to previouslyBound?.networkHandle,
                    "requestedNetworkHandle" to network.networkHandle, "coreStopped" to coreStopped.get(), "restartRequired" to true))
            check(closeLocked()) { "Unable to close Hiddify test Core before network rebind/recovery" }
        }
        check(connectivityManager.bindProcessToNetwork(network)) {
            "Unable to bind isolated Hiddify test process to selected physical Network"
        }
        boundNetworkHandle = network.networkHandle
        val coreWasAlreadySetup = setupComplete
        try {
            setupLocked()
            if (coreWasAlreadySetup) applyCurrentNetworkSettingsLocked()
        } catch (error: Throwable) {
            connectivityManager.bindProcessToNetwork(null)
            throw error
        }
        coreStopped.set(false)
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "HIDDIFY_TEST_CORE_START_BEGIN",
            module = TAG,
            fields = mapOf(
                "profileSha256" to digest,
                "profileChars" to rawProfile.length,
                "networkHandle" to network.networkHandle,
                "testKind" to testKind,
                "mixedPort" to mixedPort,
                "tunEnabled" to false
            )
        )

        val profileDirectory = File(tempDirectory ?: error("Hiddify test Core temp directory is unavailable"), "parsed-profiles")
        val configFile = File(profileDirectory, "$digest.conf")
        try {
            check(profileDirectory.isDirectory || profileDirectory.mkdirs()) {
                "Unable to create Hiddify test parsed-profile directory"
            }
            // Use Hiddify Next's official protected-profile Parse path. It writes
            // the validated representation to configFile, which Start then reads.
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "HIDDIFY_PROFILE_PARSE_BEGIN",
                module = TAG,
                fields = mapOf("profileSha256" to digest, "inputChars" to rawProfile.length)
            )
            val normalizedConfig = try {
                coreParseConfig(rawProfile, configFile.absolutePath, "", "", false)
            } catch (error: Throwable) {
                runCatching { configFile.delete() }
                DiagnosticLogger.error(
                    category = "ENGINE",
                    event = "HIDDIFY_PROFILE_PARSE_FAILED",
                    module = TAG,
                    error = error,
                    fields = mapOf("profileSha256" to digest, "inputChars" to rawProfile.length)
                )
                throw error
            }
            check(configFile.isFile && configFile.length() > 0L) {
                "Hiddify profile parser did not persist the validated profile"
            }
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "HIDDIFY_PROFILE_PARSE_SUCCEEDED",
                module = TAG,
                fields = mapOf(
                    "profileSha256" to digest,
                    "inputChars" to rawProfile.length,
                    "parserResponseChars" to normalizedConfig.length
                )
            )
            var rpc = lifecycleRpc ?: error("Hiddify test lifecycle gRPC client is unavailable")
            val previousDigest = currentProfileSha256
            var reloadUsed = setupComplete && previousDigest != null
            var restartFallbackUsed = false
            var statusBeforeStartForSession = statusSequence.get()
            var lifecycleStateForSession: CoreStates? = null
            if (reloadUsed) {
                DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_HOT_RELOAD_BEGIN",
                    module = TAG, fields = mapOf("previousProfileSha256" to previousDigest,
                        "candidateProfileSha256" to digest, "networkHandle" to network.networkHandle,
                        "testKind" to testKind, "port" to mixedPort, "tunEnabled" to false))
                try {
                    val statusBeforeReload = statusSequence.get()
                    statusBeforeStartForSession = statusBeforeReload
                    val response = rpc.hotReloadBlocking(configFile.absolutePath, digest)
                    lifecycleStateForSession = response.core_state
                    recordLifecycleResponse("HIDDIFY_TEST_HOT_RELOAD_RESPONSE", response, digest, testKind)
                    check(response.message_type == MessageType.EMPTY || response.message_type == MessageType.ALREADY_STARTED) {
                        "Hiddify test HotReload rejected: ${response.message_type} ${response.message}"
                    }
                    check(response.core_state in setOf(CoreStates.STARTING, CoreStates.STARTED,
                        CoreStates.WAITING, CoreStates.NO_AVAILABLE_PROXIES)) {
                        "Hiddify test HotReload returned unexpected state: ${response.core_state}"
                    }
                    if (!awaitCoreStarted(18_000L, response.core_state, statusBeforeReload)) {
                        throw CoreStartupTimeoutException(
                            "CoreInfoListener did not confirm STARTED after test HotReload"
                        )
                    }
                } catch (reloadError: Throwable) {
                    if (reloadError is java.util.concurrent.CancellationException || reloadError is InterruptedException || Thread.currentThread().isInterrupted) {
                        Thread.currentThread().interrupt()
                        throw reloadError
                    }
                    DiagnosticLogger.error(category = "ENGINE", event = "HIDDIFY_TEST_HOT_RELOAD_FAILED_RESTART_FALLBACK",
                        module = TAG, error = reloadError,
                        fields = mapOf("previousProfileSha256" to previousDigest, "candidateProfileSha256" to digest,
                            "testKind" to testKind, "fallback" to "STOP_CLOSE_SETUP_START",
                            "networkHandle" to network.networkHandle))
                    check(closeLocked()) { "Hiddify test Core could not be safely closed after HotReload failure" }
                    check(connectivityManager.bindProcessToNetwork(network)) {
                        "Unable to restore physical Network binding after test HotReload fallback"
                    }
                    boundNetworkHandle = network.networkHandle
                    setupLocked()
                    coreStopped.set(false)
                    // Close may have removed the prior profile file when both profiles share a digest.
                    val fallbackParse = coreParseConfig(rawProfile, configFile.absolutePath, "", "", false)
                    check(configFile.isFile && configFile.length() > 0L) {
                        "Hiddify test fallback Parse did not persist the candidate profile"
                    }
                    DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_RESTART_FALLBACK_PROFILE_REPARSED",
                        module = TAG, fields = mapOf("candidateProfileSha256" to digest,
                            "parserResponseBytes" to fallbackParse.toByteArray(Charsets.UTF_8).size,
                            "testKind" to testKind))
                    rpc = lifecycleRpc ?: error("Hiddify test lifecycle RPC unavailable after fallback setup")
                    val statusBeforeStart = statusSequence.get()
                    statusBeforeStartForSession = statusBeforeStart
                    val startResponse = rpc.startBlocking(configFile.absolutePath, digest)
                    lifecycleStateForSession = startResponse.core_state
                    recordLifecycleResponse("HIDDIFY_TEST_RESTART_FALLBACK_START_RESPONSE", startResponse, digest, testKind)
                    check(startResponse.message_type == MessageType.EMPTY ||
                        (startResponse.message_type == MessageType.ALREADY_STARTED &&
                            startResponse.core_state in setOf(CoreStates.STARTING, CoreStates.STARTED, CoreStates.WAITING, CoreStates.NO_AVAILABLE_PROXIES))) {
                        "Hiddify test fallback Start rejected: ${startResponse.message_type} ${startResponse.message}"
                    }
                    if (!awaitCoreStarted(18_000L, startResponse.core_state, statusBeforeStart)) {
                        throw CoreStartupTimeoutException(
                            "CoreInfoListener did not confirm STARTED after restart fallback"
                        )
                    }
                    reloadUsed = false
                    restartFallbackUsed = true
                    DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_RESTART_FALLBACK_SUCCEEDED",
                        module = TAG, fields = mapOf("candidateProfileSha256" to digest, "testKind" to testKind,
                            "networkHandle" to network.networkHandle, "tunEnabled" to false))
                }
            } else {
                val statusBeforeStart = statusSequence.get()
                statusBeforeStartForSession = statusBeforeStart
                val startResponse = rpc.startBlocking(configFile.absolutePath, digest)
                lifecycleStateForSession = startResponse.core_state
                recordLifecycleResponse("HIDDIFY_TEST_START_RESPONSE", startResponse, digest, testKind)
                check(startResponse.message_type == MessageType.EMPTY ||
                    (startResponse.message_type == MessageType.ALREADY_STARTED &&
                        startResponse.core_state in setOf(CoreStates.STARTING, CoreStates.STARTED, CoreStates.WAITING, CoreStates.NO_AVAILABLE_PROXIES))) {
                    "Hiddify test Start rejected: ${startResponse.message_type} ${startResponse.message}"
                }
                if (!awaitCoreStarted(18_000L, startResponse.core_state, statusBeforeStart)) {
                    throw CoreStartupTimeoutException(
                        "CoreInfoListener did not confirm STARTED after test Start"
                    )
                }
            }
            val proxyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            var socksReady = isSocksReady(mixedPort)
            while (!socksReady && System.nanoTime() < proxyDeadline) {
                check(!coreStopped.get()) { "Hiddify test Core stopped during proxy readiness" }
                check(isBoundTo(network)) { "Selected physical Network binding changed during Hiddify startup" }
                socksReady = isSocksReady(mixedPort)
                if (!socksReady) Thread.sleep(100L)
            }
            check(!coreStopped.get()) { "Hiddify test Core stopped before session commit" }
            check(isBoundTo(network)) { "Selected physical Network binding changed before session commit" }
            val observedState = if (statusSequence.get() > statusBeforeStartForSession) lastCoreState else lifecycleStateForSession
            val coreHasNoProxy = GoatHiddifyTestCoreStatePolicy.proxyMayBeUnavailable(observedState)
            if (!socksReady && !coreHasNoProxy) {
                throw CoreProxyReadinessTimeoutException(
                    "Hiddify Core is running but SOCKS listener did not become ready; coreState=${observedState?.name}"
                )
            }
            activeSession = true
            val previousPath = currentConfigPath
            currentProfileSha256 = digest
            currentConfigPath = configFile.absolutePath
            if (previousPath != null && previousPath != configFile.absolutePath) runCatching { File(previousPath).delete() }
            DiagnosticLogger.record(
                category = "ENGINE",
                event = when {
                    !socksReady -> "HIDDIFY_TEST_CORE_RUNNING_PROXY_NOT_READY"
                    reloadUsed -> "HIDDIFY_TEST_HOT_RELOAD_SUCCEEDED"
                    restartFallbackUsed -> "HIDDIFY_TEST_RESTART_FALLBACK_SUCCEEDED"
                    else -> "HIDDIFY_TEST_CORE_READY"
                },
                level = if (socksReady) "INFO" else "WARN",
                module = TAG,
                fields = mapOf("profileSha256" to digest, "networkHandle" to network.networkHandle,
                    "port" to mixedPort, "tunEnabled" to false, "reloadUsed" to reloadUsed,
                    "restartFallbackUsed" to restartFallbackUsed, "testKind" to testKind,
                    "previousProfileSha256" to previousDigest,
                    "networkBindingPreserved" to (boundNetworkHandle == network.networkHandle),
                    "coreState" to observedState?.name, "coreRunning" to true, "socksReady" to socksReady)
            )
            return Session(mixedPort, digest, configFile.absolutePath, testKind, socksReady)
        } catch (error: Throwable) {
            val threadWasInterrupted = Thread.interrupted()
            DiagnosticLogger.error(
                category = "ENGINE",
                event = "HIDDIFY_TEST_CORE_START_FAILED",
                module = TAG,
                error = error,
                fields = mapOf("profileSha256" to digest, "networkHandle" to network.networkHandle)
            )
            if (error is CoreStartupTimeoutException || error is CoreProxyReadinessTimeoutException) {
                DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_INFRASTRUCTURE_START_FAILURE",
                    level = "WARN", module = TAG, message = error.message.orEmpty(),
                    fields = mapOf("profileSha256" to digest, "testKind" to testKind,
                        "profileCooldownApplied" to false, "statusSequence" to statusSequence.get(),
                        "lastCoreState" to lastCoreState?.name, "socksReady" to isSocksReady(mixedPort)))
            }
            runCatching { coreCancelStart() }
            val monitorStopped = stopStatusMonitorLocked()
            val stopOk = runCatching {
                val response = lifecycleRpc?.stopBlocking()
                    ?: error("Hiddify test lifecycle gRPC client is unavailable")
                check(response.message_type == MessageType.EMPTY ||
                    response.message_type == MessageType.ALREADY_STOPPED) {
                    "Hiddify test Stop rejected: ${response.message_type} ${response.message}"
                }
            }.isSuccess
            val listenerClosedBeforeClose = !isSocksReady(mixedPort)
            val coreCloseOk = runCatching { coreClose(MODE_GRPC_BACKGROUND_INSECURE) }.isSuccess
            val listenerClosedAfterClose = awaitSocksClosed(mixedPort, 3L)
            val platformCloseOk = coreCloseOk && runCatching { platform?.close() }.isSuccess
            val resourcesReleased = monitorStopped && coreCloseOk && listenerClosedAfterClose && platformCloseOk
            if (resourcesReleased) {
                runCatching { clearCoreStoppedListener() }
                platform = null
                lifecycleRpc = null
                grpcListenAddress = null
                setupComplete = false
                currentProfileSha256 = null
                currentConfigPath = null
                tempDirectory = null
                connectivityManager.bindProcessToNetwork(null)
                boundNetworkHandle = null
                runCatching { configFile.delete() }
            }
            poisoned = !resourcesReleased
            activeSession = false
            if (poisoned) {
                Log.e(TAG, "HIDDIFY_TEST_START_CLEANUP_UNCONFIRMED stop=$stopOk close=$coreCloseOk listenerClosedBefore=$listenerClosedBeforeClose listenerClosedAfter=$listenerClosedAfterClose")
            }
            if (threadWasInterrupted || error is InterruptedException || error is java.util.concurrent.CancellationException) {
                Thread.currentThread().interrupt()
            }
            throw error
        }
    }

    /**
     * Prefer CoreInfoListener, but reconcile a broken streaming transport with
     * the unary lifecycle response and the real SOCKS listener. gRPC streams can
     * terminate without grpc-status while the Core is already STARTED.
     */
    private fun awaitCoreStarted(
        timeoutMs: Long,
        lifecycleState: CoreStates? = null,
        sequenceBeforeStart: Long = statusSequence.get()
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (coreStopped.get()) return false
            val sequence = statusSequence.get()
            val observedState = lastCoreState
            if (sequence > sequenceBeforeStart && GoatHiddifyTestCoreStatePolicy.isCoreRunning(observedState)) {
                DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_CORE_RUNNING_CONFIRMED",
                    module = TAG, fields = mapOf("coreState" to observedState?.name,
                        "statusSequence" to sequence, "sequenceBeforeStart" to sequenceBeforeStart,
                        "proxyReady" to isSocksReady(mixedPort), "confirmation" to "PERSISTENT_STATUS_STREAM"))
                return true
            }
            if (sequence > sequenceBeforeStart && observedState == CoreStates.STOPPED) {
                DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_CORE_REPORTED_STOPPED_AFTER_START",
                    level = "ERROR", module = TAG, fields = mapOf("statusSequence" to sequence,
                        "sequenceBeforeStart" to sequenceBeforeStart, "message" to lastCoreMessage.take(500)))
                return false
            }
            if (GoatHiddifyTestCoreStatePolicy.isCoreRunning(lifecycleState) &&
                lifecycleState != CoreStates.STARTING) {
                DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_CORE_RUNNING_CONFIRMED",
                    module = TAG, fields = mapOf("coreState" to lifecycleState?.name,
                        "statusSequence" to sequence, "sequenceBeforeStart" to sequenceBeforeStart,
                        "proxyReady" to isSocksReady(mixedPort), "confirmation" to "START_RPC_RESPONSE"))
                return true
            }
            if (isSocksReady(mixedPort)) {
                DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_CORE_RUNNING_STATUS_DEGRADED",
                    level = "WARN", module = TAG, fields = mapOf("lifecycleState" to lifecycleState?.name,
                        "lastObservedCoreState" to observedState?.name, "statusSequence" to sequence,
                        "sequenceBeforeStart" to sequenceBeforeStart, "proxyReady" to true))
                return true
            }
            try { Thread.sleep(100L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_CORE_START_CONFIRMATION_TIMEOUT",
            level = "ERROR", module = TAG,
            fields = mapOf("timeoutMs" to timeoutMs, "lifecycleState" to lifecycleState?.name,
                "lastObservedCoreState" to lastCoreState?.name, "lastCoreMessage" to lastCoreMessage.take(500),
                "statusSequence" to statusSequence.get(), "sequenceBeforeStart" to sequenceBeforeStart,
                "socksReady" to isSocksReady(mixedPort)))
        return false
    }

    /**
     * Runs the pinned Hiddify Core's official UrlTest against the currently
     * selected outbound and reads its result from the official OutboundsInfo
     * stream. Throughput verdicts remain with the existing dual-target policy;
     * this API supplies Core-native outbound reachability/latency.
     */
    fun testActiveOutbound(session: Session): OfficialOutboundUrlTestResult = synchronized(processLock) {
        check(activeSession) { "Hiddify test session is not active" }
        check(session.profileSha256.isNotBlank()) { "Hiddify test session identity is empty" }
        val rpc = lifecycleRpc ?: error("Hiddify outbound-test RPC client is unavailable")

        runBlocking(Dispatchers.IO) {
            val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val stream = rpc.openOutboundInfoStream(streamScope)
            try {
                stream.begin()
                val initial = withTimeout(5_000L) { stream.responses.receive() }
                val initialInfo = HiddifyOutboundSelection.selected(initial)

                val response = rpc.urlTestActiveBlocking()
                check(response.code == ResponseCode.OK) {
                    "Hiddify Core UrlTestActive rejected: ${response.code} ${response.message}"
                }

                val updatedInfo = withTimeoutOrNull(12_000L) {
                    while (true) {
                        val candidate = HiddifyOutboundSelection.selected(stream.responses.receive())
                        // URL-test timestamps distinguish a fresh result even when the
                        // measured delay is identical to the cached result.
                        if (HiddifyOutboundSelection.isFresh(initialInfo, candidate)) {
                            return@withTimeoutOrNull candidate
                        }
                    }
                    null
                }
                // A cached pre-request result must never be promoted to a fresh health verdict.
                val selected = updatedInfo
                val delayMs = selected?.url_test_delay?.takeIf {
                    HiddifyOutboundSelection.isValidUrlTestDelay(it)
                }
                val coreError = selected?.error?.takeIf { it.isNotBlank() }
                val normalizedError = coreError ?: if (selected != null && delayMs == null) {
                    HiddifyOutboundSelection.INVALID_URL_TEST_DELAY_REASON
                } else null
                OfficialOutboundUrlTestResult(
                    requestAccepted = true,
                    outboundTag = selected?.tag,
                    delayMs = delayMs,
                    error = normalizedError,
                    updatedAfterRequest = updatedInfo != null
                )
            } finally {
                stream.cancel()
                streamScope.cancel()
            }
        }
    }

    /** Run the exact Core-native DownloadTest used by Hiddify Next Android. */
    fun testDownloadSpeed(session: Session, sizeBytes: Long): HiddifyCoreDownloadTestResult =
        synchronized(processLock) {
            check(activeSession && session.profileSha256 == currentProfileSha256) {
                "Hiddify test session is not active or no longer owns the current profile"
            }
            val rpc = lifecycleRpc ?: error("Hiddify Core download-test RPC client is unavailable")
            val result = runBlocking(Dispatchers.IO) { rpc.downloadTestAndAwait(sizeBytes) }
            DiagnosticLogger.record(
                category = "TEST",
                event = "HIDDIFY_CORE_DOWNLOAD_TEST_RESULT",
                level = if (result.status == "PASS") "INFO" else "WARN",
                module = TAG,
                message = result.error.orEmpty(),
                fields = mapOf(
                    "testKind" to session.testKind,
                    "requestedBytes" to result.requestedBytes,
                    "parallel" to 1,
                    "outboundTag" to result.outboundTag,
                    "requestAccepted" to result.requestAccepted,
                    "updatedAfterRequest" to result.updatedAfterRequest,
                    "downloadSpeedBytesPerSecond" to result.speedBytesPerSecond,
                    "status" to result.status,
                    "responseCode" to result.responseCode,
                )
            )
            result
        }

    /** Release the candidate lease but retain Core and physical-network binding for the next HotReload. */
    fun stop(session: Session): Boolean = synchronized(processLock) {
        if (!activeSession) return@synchronized !poisoned
        if (session.profileSha256 != currentProfileSha256) {
            DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_SESSION_RELEASE_REJECTED",
                level = "ERROR", module = TAG, fields = mapOf("sessionProfileSha256" to session.profileSha256,
                    "currentProfileSha256" to currentProfileSha256, "testKind" to session.testKind, "reason" to "STALE_SESSION"))
            return@synchronized false
        }
        activeSession = false
        val listenerReady = isSocksReady(session.port)
        if (!listenerReady || coreStopped.get()) {
            DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_WARM_CORE_REUSE_DISABLED",
                level = "WARN", module = TAG,
                fields = mapOf("profileSha256" to session.profileSha256, "testKind" to session.testKind,
                    "socksListenerReady" to listenerReady, "coreStopped" to coreStopped.get(),
                    "fallback" to "FULL_CORE_CLOSE"))
            return@synchronized closeLocked()
        }
        DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_SESSION_RELEASED",
            module = TAG, fields = mapOf("profileSha256" to session.profileSha256, "testKind" to session.testKind,
                "coreKeptWarm" to true, "networkHandle" to boundNetworkHandle, "socksListenerStillReady" to listenerReady))
        !poisoned
    }

    fun isWarm(): Boolean = synchronized(processLock) {
        setupComplete && !poisoned && !coreStopped.get() && isSocksReady(mixedPort)
    }

    /** Full teardown for service destruction, physical-network change or recovery. */
    fun close(): Boolean = synchronized(processLock) { closeLocked() }

    private fun closeLocked(): Boolean {
        // Join the listener before native Stop/Close. A server-stream close caused
        // by STOPPING is expected, and must never race the next Core lifecycle.
        val monitorStopped = stopStatusMonitorLocked()
        if (!setupComplete && platform == null) {
            activeSession = false
            connectivityManager.bindProcessToNetwork(null)
            boundNetworkHandle = null
            return monitorStopped && !poisoned
        }
        runCatching { coreCancelStart() }
        var stopOk = false
        try {
            val response = lifecycleRpc?.stopBlocking() ?: error("Hiddify test lifecycle gRPC client is unavailable")
            check(response.message_type == MessageType.EMPTY || response.message_type == MessageType.ALREADY_STOPPED) {
                "Hiddify test Stop rejected: ${response.message_type} ${response.message}"
            }
            stopOk = true
        } catch (error: Throwable) {
            DiagnosticLogger.error(category = "ENGINE", event = "HIDDIFY_TEST_STOP_FAILED", module = TAG, error = error)
        }
        // Stop may leave the SOCKS listener open until native Close runs.
        // Do not wait 15 seconds here: worker shutdown has a 12-second deadline.
        val listenerClosedBeforeClose = !isSocksReady(mixedPort)
        // Core Close is the final native teardown barrier; invoke it immediately.
        val coreCloseOk = runCatching { coreClose(MODE_GRPC_BACKGROUND_INSECURE) }
            .onFailure { DiagnosticLogger.error(category = "ENGINE", event = "HIDDIFY_TEST_CLOSE_FAILED", module = TAG, error = it) }.isSuccess
        val listenerClosedAfterClose = awaitSocksClosed(mixedPort, 3L)
        val platformCloseOk = coreCloseOk && runCatching { platform?.close() }
            .onFailure { DiagnosticLogger.error(category = "ENGINE", event = "HIDDIFY_TEST_PLATFORM_CLOSE_FAILED", module = TAG, error = it) }.isSuccess
        val closingProfileSha256 = currentProfileSha256
        val stopped = monitorStopped && coreCloseOk && listenerClosedAfterClose && platformCloseOk
        if (stopped) {
            runCatching { clearCoreStoppedListener() }
            platform = null
            lifecycleRpc = null
            grpcListenAddress = null
            activeSession = false
            setupComplete = false
            currentConfigPath?.let { runCatching { File(it).delete() } }
            currentConfigPath = null
            currentProfileSha256 = null
            tempDirectory = null
            connectivityManager.bindProcessToNetwork(null)
            boundNetworkHandle = null
        }
        poisoned = !stopped
        DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_CORE_STOP_VERIFIED",
            level = if (stopped) "INFO" else "ERROR", module = TAG,
            fields = mapOf("profileSha256" to (closingProfileSha256 ?: "NONE"), "stopCall" to stopOk,
                "closeCall" to coreCloseOk, "listenerClosedBeforeClose" to listenerClosedBeforeClose,
                "listenerClosedAfterClose" to listenerClosedAfterClose,
                "statusMonitorStopped" to monitorStopped, "stopped" to stopped,
                "networkBindingReleased" to (connectivityManager.boundNetworkForProcess == null)))
        return stopped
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
            socket.getInputStream().read() == 0x05 && socket.getInputStream().read() == 0x00
        }
    } catch (_: Exception) {
        false
    }
}
