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
import com.gmvpn.engine.hiddify.HiddifyOutboundSelection
import com.gmvpn.engine.hiddify.HiddifyGrpcEndpoint
import com.hiddify.core.api.v2.hcore.CoreStates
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Hiddify Core test runtime for isolated full-test and Active/Reserve health processes.
 *
 * It never creates a TUN. The process is explicitly bound to a validated
 * physical Network, and Hiddify's default non-TUN profile mode exposes the
 * local mixed/SOCKS listener on 127.0.0.1:12334.
 */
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
    @Volatile private var currentProfileSha256: String? = null
    @Volatile private var currentConfigPath: String? = null
    @Volatile private var boundNetworkHandle: Long? = null

    data class Session internal constructor(
        val port: Int,
        val profileSha256: String,
        val configPath: String,
        val testKind: String = "GENERAL"
    )

    data class OfficialOutboundUrlTestResult(
        val requestAccepted: Boolean,
        val outboundTag: String?,
        val delayMs: Int?,
        val error: String?,
        val updatedAfterRequest: Boolean
    )

    private class CoreStartupTimeoutException(message: String) : IllegalStateException(message)
    private class CoreStartupCooldownException(message: String) : IllegalStateException(message)

    companion object {
        private const val TAG = "GoatHiddifyTestCore"
        private const val MODE_GRPC_BACKGROUND_INSECURE = 4
        private const val CORE_STARTUP_FAILURE_COOLDOWN_MS = 60_000L
        private val processLock = Any()
        private val startupFailureCooldowns = ConcurrentHashMap<String, Long>()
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
            val settings = HiddifySettingsPayload.proxy(
                mixedPort = mixedPort,
                clashApiPort = clashApiPort,
                debug = BuildConfig.DEBUG,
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
    }

    fun start(rawProfile: String, network: Network, testKind: String = "GENERAL"): Session = synchronized(processLock) {
        require(rawProfile.isNotBlank()) { "Hiddify test profile is empty" }
        check(!poisoned) { "Previous Hiddify test Core shutdown is unconfirmed" }
        check(!activeSession) { "A Hiddify test session is already active" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(rawProfile.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val cooldownKey = digest + "|" + network.networkHandle
        val nowMs = System.currentTimeMillis()
        val cooldownUntilMs = startupFailureCooldowns[cooldownKey]
        if (cooldownUntilMs != null && cooldownUntilMs > nowMs) {
            val remainingMs = cooldownUntilMs - nowMs
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "HIDDIFY_TEST_CORE_START_COOLDOWN",
                level = "WARN",
                module = TAG,
                fields = mapOf(
                    "profileSha256" to digest,
                    "networkHandle" to network.networkHandle,
                    "testKind" to testKind,
                    "remainingMs" to remainingMs,
                    "cooldownMs" to CORE_STARTUP_FAILURE_COOLDOWN_MS
                )
            )
            throw CoreStartupCooldownException(
                "Hiddify Core startup cooldown for this profile/network: ${remainingMs}ms remaining"
            )
        }
        if (cooldownUntilMs != null) startupFailureCooldowns.remove(cooldownKey, cooldownUntilMs)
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
        try {
            setupLocked()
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
            if (reloadUsed) {
                DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_HOT_RELOAD_BEGIN",
                    module = TAG, fields = mapOf("previousProfileSha256" to previousDigest,
                        "candidateProfileSha256" to digest, "networkHandle" to network.networkHandle,
                        "testKind" to testKind, "port" to mixedPort, "tunEnabled" to false))
                try {
                    val response = rpc.hotReloadBlocking(configFile.absolutePath, digest)
                    check(response.message_type == MessageType.EMPTY || response.message_type == MessageType.ALREADY_STARTED) {
                        "Hiddify test HotReload rejected: ${response.message_type} ${response.message}"
                    }
                    check(response.core_state in setOf(CoreStates.STARTING, CoreStates.STARTED,
                        CoreStates.WAITING, CoreStates.NO_AVAILABLE_PROXIES)) {
                        "Hiddify test HotReload returned unexpected state: ${response.core_state}"
                    }
                    if (!awaitCoreStarted(12_000L, response.core_state)) {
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
                    val startResponse = rpc.startBlocking(configFile.absolutePath, digest)
                    check(startResponse.message_type == MessageType.EMPTY ||
                        (startResponse.message_type == MessageType.ALREADY_STARTED &&
                            startResponse.core_state in setOf(CoreStates.STARTING, CoreStates.STARTED, CoreStates.WAITING, CoreStates.NO_AVAILABLE_PROXIES))) {
                        "Hiddify test fallback Start rejected: ${startResponse.message_type} ${startResponse.message}"
                    }
                    if (!awaitCoreStarted(12_000L, startResponse.core_state)) {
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
                val startResponse = rpc.startBlocking(configFile.absolutePath, digest)
                check(startResponse.message_type == MessageType.EMPTY ||
                    (startResponse.message_type == MessageType.ALREADY_STARTED &&
                        startResponse.core_state in setOf(CoreStates.STARTING, CoreStates.STARTED, CoreStates.WAITING, CoreStates.NO_AVAILABLE_PROXIES))) {
                    "Hiddify test Start rejected: ${startResponse.message_type} ${startResponse.message}"
                }
                if (!awaitCoreStarted(12_000L, startResponse.core_state)) {
                    throw CoreStartupTimeoutException(
                        "CoreInfoListener did not confirm STARTED after test Start"
                    )
                }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            while (System.nanoTime() < deadline) {
                check(!coreStopped.get()) { "Hiddify test Core stopped during startup" }
                check(isBoundTo(network)) { "Selected physical Network binding changed during Hiddify startup" }
                if (isSocksReady(mixedPort) && !coreStopped.get()) {
                    activeSession = true
                    val previousPath = currentConfigPath
                    currentProfileSha256 = digest
                    currentConfigPath = configFile.absolutePath
                    if (previousPath != null && previousPath != configFile.absolutePath) runCatching { File(previousPath).delete() }
                    DiagnosticLogger.record(
                        category = "ENGINE",
                        event = when { reloadUsed -> "HIDDIFY_TEST_HOT_RELOAD_SUCCEEDED"; restartFallbackUsed -> "HIDDIFY_TEST_RESTART_FALLBACK_SUCCEEDED"; else -> "HIDDIFY_TEST_CORE_READY" },
                        module = TAG,
                        fields = mapOf(
                            "profileSha256" to digest,
                            "networkHandle" to network.networkHandle,
                            "port" to mixedPort,
                            "tunEnabled" to false,
                            "reloadUsed" to reloadUsed,
                            "restartFallbackUsed" to restartFallbackUsed,
                            "testKind" to testKind,
                            "previousProfileSha256" to previousDigest,
                            "networkBindingPreserved" to (boundNetworkHandle == network.networkHandle)
                        )
                    )
                    return Session(mixedPort, digest, configFile.absolutePath, testKind)
                }
                Thread.sleep(100L)
            }
            throw IllegalStateException("Hiddify test SOCKS listener did not become ready on $mixedPort")
        } catch (error: Throwable) {
            val threadWasInterrupted = Thread.interrupted()
            DiagnosticLogger.error(
                category = "ENGINE",
                event = "HIDDIFY_TEST_CORE_START_FAILED",
                module = TAG,
                error = error,
                fields = mapOf("profileSha256" to digest, "networkHandle" to network.networkHandle)
            )
            if (error is CoreStartupTimeoutException) {
                val failedAtMs = System.currentTimeMillis()
                val cooldownUntil = failedAtMs + CORE_STARTUP_FAILURE_COOLDOWN_MS
                startupFailureCooldowns[cooldownKey] = cooldownUntil
                startupFailureCooldowns.entries.toList().forEach { entry ->
                    if (entry.value <= failedAtMs) startupFailureCooldowns.remove(entry.key, entry.value)
                }
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = "HIDDIFY_TEST_CORE_START_COOLDOWN_SET",
                    level = "WARN",
                    module = TAG,
                    message = error.message.orEmpty(),
                    fields = mapOf(
                        "profileSha256" to digest,
                        "networkHandle" to network.networkHandle,
                        "testKind" to testKind,
                        "cooldownMs" to CORE_STARTUP_FAILURE_COOLDOWN_MS,
                        "cooldownUntilMs" to cooldownUntil
                    )
                )
            }
            runCatching { coreCancelStart() }
            val stopOk = runCatching {
                val response = lifecycleRpc?.stopBlocking()
                    ?: error("Hiddify test lifecycle gRPC client is unavailable")
                check(response.message_type == MessageType.EMPTY ||
                    response.message_type == MessageType.ALREADY_STOPPED) {
                    "Hiddify test Stop rejected: ${response.message_type} ${response.message}"
                }
            }.isSuccess
            val listenerClosedBeforeClose = awaitSocksClosed(mixedPort, 5L)
            val coreCloseOk = runCatching { coreClose(MODE_GRPC_BACKGROUND_INSECURE) }.isSuccess
            val listenerClosedAfterClose = awaitSocksClosed(mixedPort, 5L)
            val platformCloseOk = coreCloseOk && runCatching { platform?.close() }.isSuccess
            val resourcesReleased = coreCloseOk && listenerClosedAfterClose && platformCloseOk
            if (resourcesReleased) {
                runCatching { clearCoreStoppedListener() }
                platform = null
                lifecycleRpc = null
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
    private fun awaitCoreStarted(timeoutMs: Long, lifecycleState: CoreStates? = null): Boolean = runBlocking(Dispatchers.IO) {
        val rpc = lifecycleRpc ?: return@runBlocking false
        val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stream = rpc.openStatusStream(streamScope)
        try {
            stream.begin()
            val streamConfirmed = try {
                withTimeoutOrNull(timeoutMs) {
                    var sawStarting = false
                    while (true) {
                        val info = stream.responses.receive()
                        if (info.core_state == CoreStates.STARTING) sawStarting = true
                        DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_CORE_STATUS",
                            module = TAG, fields = mapOf("coreState" to info.core_state.name,
                                "messageType" to info.message_type.name, "message" to info.message.take(500)))
                        if (info.core_state == CoreStates.STARTED) return@withTimeoutOrNull true
                        if (info.core_state == CoreStates.STOPPED && sawStarting) return@withTimeoutOrNull false
                    }
                    false
                } ?: false
            } catch (error: Exception) {
                if (error is java.util.concurrent.CancellationException ||
                    error is InterruptedException || Thread.currentThread().isInterrupted) {
                    throw error
                }
                DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_TEST_STATUS_STREAM_FAILED_RECONCILED",
                    level = "WARN", module = TAG, message = error.message.orEmpty(),
                    fields = mapOf("lifecycleState" to lifecycleState?.name, "socksReady" to isSocksReady(mixedPort)))
                false
            }
            streamConfirmed || (lifecycleState == CoreStates.STARTED && isSocksReady(mixedPort) && !coreStopped.get())
        } finally {
            stream.cancel()
            streamScope.cancel()
        }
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
                        if (candidate != null &&
                            (initialInfo == null ||
                                candidate.url_test_time != initialInfo.url_test_time ||
                                candidate.url_test_delay != initialInfo.url_test_delay ||
                                candidate.error != initialInfo.error)
                        ) return@withTimeoutOrNull candidate
                    }
                    null
                }
                val selected = updatedInfo ?: initialInfo
                OfficialOutboundUrlTestResult(
                    requestAccepted = true,
                    outboundTag = selected?.tag,
                    delayMs = selected?.url_test_delay?.takeIf { it > 0 },
                    error = selected?.error?.takeIf { it.isNotBlank() },
                    updatedAfterRequest = updatedInfo != null
                )
            } finally {
                stream.cancel()
                streamScope.cancel()
            }
        }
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
        if (!setupComplete && platform == null) {
            activeSession = false
            connectivityManager.bindProcessToNetwork(null)
            boundNetworkHandle = null
            return !poisoned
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
        val listenerClosedBeforeClose = awaitSocksClosed(mixedPort, 15L)
        // Core Close is the final native teardown barrier; invoke it even if Stop leaves a listener behind.
        val coreCloseOk = runCatching { coreClose(MODE_GRPC_BACKGROUND_INSECURE) }
            .onFailure { DiagnosticLogger.error(category = "ENGINE", event = "HIDDIFY_TEST_CLOSE_FAILED", module = TAG, error = it) }.isSuccess
        val listenerClosedAfterClose = awaitSocksClosed(mixedPort, 5L)
        val platformCloseOk = coreCloseOk && runCatching { platform?.close() }
            .onFailure { DiagnosticLogger.error(category = "ENGINE", event = "HIDDIFY_TEST_PLATFORM_CLOSE_FAILED", module = TAG, error = it) }.isSuccess
        val closingProfileSha256 = currentProfileSha256
        val stopped = coreCloseOk && listenerClosedAfterClose && platformCloseOk
        if (stopped) {
            runCatching { clearCoreStoppedListener() }
            platform = null
            lifecycleRpc = null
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
                "listenerClosedAfterClose" to listenerClosedAfterClose, "stopped" to stopped,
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
