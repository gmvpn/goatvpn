package com.goatvpn.app.engine.hiddify

import android.util.Log
import com.goatvpn.app.DiagnosticLogger
import com.hiddify.core.CoreStoppedListener
import com.hiddify.core.SetupOptions
import com.hiddify.core.cancelStart as coreCancelStart
import com.hiddify.core.clearCoreStoppedListener
import com.hiddify.core.close as coreClose
import com.hiddify.core.parseConfig as coreParseConfig
import com.hiddify.core.redirectStderr as coreRedirectStderr
import com.hiddify.core.setCoreStoppedListener
import com.hiddify.core.setRuntimeOptions as coreSetRuntimeOptions
import com.hiddify.core.setupWithPlatform
import com.hiddify.core.start as coreStart
import com.hiddify.core.stop as coreStop
import com.gmvpn.engine.hiddify.HiddifyCoreLifecycleRpc
import com.gmvpn.engine.hiddify.HiddifyCoreDownloadTestResult
import com.gmvpn.engine.hiddify.HiddifyOutboundSelection
import com.gmvpn.engine.hiddify.HiddifyCoreStatusStream
import com.gmvpn.engine.hiddify.HiddifySystemInfoStream
import com.gmvpn.engine.hiddify.HiddifyCoreSettingsRpc
import com.hiddify.core.api.v2.hcore.CoreInfoResponse
import com.hiddify.core.api.v2.hcore.CoreStates
import com.hiddify.core.api.v2.hcommon.ResponseCode
import com.hiddify.core.api.v2.hcore.MessageType
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Serialized lifecycle boundary for the process-global pinned Hiddify Core.
 *
 * The production Android VPN follows Hiddify Next's managed BoxService:
 * Setup/Start/Stop/Close use native FFI, while CoreInfoListener reports the
 * Core's internal state over the background gRPC control channel.
 */
internal class GoatHiddifyCoreRuntime(
    private val platform: GoatHiddifyPlatformInterface,
    private val closeMode: Int = GoatHiddifySetupOptions.MODE_GRPC_BACKGROUND_INSECURE,
    private val onCoreStopped: (messageType: Int, message: String) -> Unit = { _, _ -> },
) {
    private enum class State { NEW, SET_UP, STARTING, STARTED, RELOADING, FAILED, STOPPING, CLOSED }

    @Volatile private var state: State = State.NEW
    @Volatile private var coreGeneration: Long = 0L
    @Volatile private var activeCloseMode: Int = closeMode
    @Volatile private var startSawStarting: Boolean = false
    @Volatile private var unexpectedStopGeneration: Long = -1L

    private var tempDirectory: File? = null
    private var activeConfigFile: File? = null
    private var lifecycleRpc: HiddifyCoreLifecycleRpc? = null
    @Volatile private var activeListenAddress: String? = null
    private var statusStream: HiddifyCoreStatusStream? = null
    private var statusJob: Job? = null
    private val statusScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var firstStatus = CompletableDeferred<CoreInfoResponse>()

    @Volatile private var lastCoreInfo: CoreInfoResponse? = null
    @Volatile private var statusSequence: Long = 0L

    private data class OfficialOutboundCheck(
        val verified: Boolean,
        val outboundTag: String?,
        val delayMs: Int?,
        val error: String?,
        val updatedAfterRequest: Boolean,
        val responseCode: String
    )

    fun currentCoreState(): String? = lastCoreInfo?.core_state?.name

    private fun reportUnexpectedStop(generation: Long, messageType: Int, message: String) {
        if (generation != coreGeneration ||
            (state != State.STARTING && state != State.STARTED) ||
            unexpectedStopGeneration == generation
        ) return
        unexpectedStopGeneration = generation
        state = State.FAILED
        Log.e(TAG, "Hiddify Core stopped unexpectedly: type=$messageType message=$message")
        runCatching { onCoreStopped(messageType, message) }
            .onFailure { Log.e(TAG, "Core-stopped observer failed", it) }
    }

    private fun stoppedListenerFor(generation: Long) = object : CoreStoppedListener {
        override fun onCoreStopped(messageType: Int, message: String) {
            reportUnexpectedStop(generation, messageType, message)
        }
    }

    private fun handleCoreInfo(info: CoreInfoResponse) {
        firstStatus.complete(info)
        lastCoreInfo = info
        statusSequence += 1L
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "HIDDIFY_CORE_STATUS",
            module = TAG,
            fields = mapOf(
                "coreState" to info.core_state.name,
                "messageType" to info.message_type.name,
                "message" to info.message.take(800),
                "runtimeState" to state.name,
            )
        )

        when (state) {
            State.STARTING -> {
                if (info.core_state == CoreStates.STARTING) startSawStarting = true
                if (info.core_state == CoreStates.STOPPED && startSawStarting) {
                    reportUnexpectedStop(coreGeneration, info.message_type.ordinal, info.message)
                }
            }
            State.STARTED -> {
                if (info.core_state == CoreStates.STOPPED) {
                    reportUnexpectedStop(coreGeneration, info.message_type.ordinal, info.message)
                }
            }
            else -> Unit
        }
    }

    private suspend fun startStatusMonitor(rpc: HiddifyCoreLifecycleRpc) {
        firstStatus = CompletableDeferred()
        statusJob = statusScope.launch {
            while (isActive && state != State.STOPPING && state != State.CLOSED) {
                val stream = rpc.openStatusStream(this)
                statusStream = stream
                try {
                    stream.begin()
                    for (info in stream.responses) handleCoreInfo(info)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    if (state != State.STOPPING && state != State.CLOSED) {
                        Log.w(TAG, "Hiddify Core status stream interrupted; reconnecting", error)
                        DiagnosticLogger.error(
                            category = "ENGINE",
                            event = "HIDDIFY_CORE_STATUS_STREAM_INTERRUPTED",
                            module = TAG,
                            error = error,
                            fields = mapOf("runtimeState" to state.name)
                        )
                    }
                } finally {
                    stream.cancel()
                    if (statusStream === stream) statusStream = null
                }
                if (state == State.STOPPING || state == State.CLOSED || !isActive) break
                delay(1_000L)
            }
        }
        // CoreInfoListener supplies the initial state. Do not send Start until
        // the listener is attached, otherwise the STARTING transition can be lost.
        withTimeout(5_000L) { firstStatus.await() }
    }

    suspend fun setup(options: SetupOptions, hiddifySettingsJson: String? = null) {
        processMutex.withLock {
            check(state == State.NEW || state == State.CLOSED) {
                "Hiddify runtime cannot setup from state=$state"
            }
            check(processOwner == null || processOwner === this) {
                "Another Hiddify Core runtime already owns this process"
            }
            processOwner = this
            activeCloseMode = options.mode
            activeListenAddress = options.listen
            state = State.FAILED
            try {
                tempDirectory = File(options.tempDir).apply {
                    check(isDirectory || mkdirs()) { "Unable to create Hiddify profile temp directory" }
                }
                GoatHiddifyCoreEnvironment.initialize()
                runCatching {
                    coreRedirectStderr(File(options.workingDir, "stderr.log").absolutePath)
                }.onFailure { Log.w(TAG, "Unable to redirect Hiddify Core stderr", it) }
                coreSetRuntimeOptions(true, 0, 16756)
                setupWithPlatform(options, platform)

                if (options.mode == GoatHiddifySetupOptions.MODE_GRPC_BACKGROUND_INSECURE) {
                    val settings = hiddifySettingsJson
                        ?: error("Hiddify settings JSON is required for GRPC_BACKGROUND setup")
                    require(options.listen.startsWith("127.0.0.1:")) {
                        "Hiddify settings gRPC must listen on IPv4 loopback"
                    }
                    val settingsSha256 = MessageDigest.getInstance("SHA-256")
                        .digest(settings.toByteArray(Charsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }
                    DiagnosticLogger.record(
                        category = "ENGINE",
                        event = "HIDDIFY_SETTINGS_APPLY_BEGIN",
                        module = TAG,
                        fields = mapOf("setupMode" to options.mode, "listen" to options.listen,
                            "settingsSha256" to settingsSha256)
                    )
                    HiddifyCoreSettingsRpc.apply(options.listen, settings)
                    DiagnosticLogger.record(
                        category = "ENGINE",
                        event = "HIDDIFY_SETTINGS_APPLY_SUCCEEDED",
                        module = TAG,
                        fields = mapOf("setupMode" to options.mode,
                            "settingsSha256" to settingsSha256)
                    )
                } else {
                    check(hiddifySettingsJson == null) {
                        "Hiddify settings must use the official gRPC API, not be silently ignored in OLD mode"
                    }
                }

                val rpc = HiddifyCoreLifecycleRpc(options.listen)
                lifecycleRpc = rpc
                startStatusMonitor(rpc)
                state = State.SET_UP
                Log.i(TAG, "Hiddify Core setup, settings and status listener completed")
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = "HIDDIFY_CORE_SETUP_COMPLETED",
                    module = TAG,
                    fields = mapOf("setupMode" to options.mode, "initialCoreState" to lastCoreInfo?.core_state?.name)
                )
            } catch (error: Throwable) {
                statusStream?.cancel()
                statusJob?.cancelAndJoin()
                statusJob = null
                statusStream = null
                lifecycleRpc = null
                val coreClosed = runCatching {
                    coreClose(options.mode)
                    platform.close()
                }.isSuccess
                if (coreClosed) {
                    activeListenAddress = null
                    runCatching { activeConfigFile?.delete() }
                    activeConfigFile = null
                    tempDirectory = null
                    processOwner = null
                    state = State.NEW
                } else {
                    state = State.FAILED
                }
                throw error
            }
        }
    }

    suspend fun start(profile: GoatHiddifyProfileInput) {
        processMutex.withLock {
            check(processOwner === this && state == State.SET_UP) {
                "Hiddify runtime cannot start from state=$state"
            }
            val generation = ++coreGeneration
            startSawStarting = false
            unexpectedStopGeneration = -1L
            state = State.STARTING
            try {
                Log.i(TAG, "Starting Hiddify Core profile id=${profile.configId} protocol=${profile.protocol}")
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = "HIDDIFY_PROFILE_PARSE_BEGIN",
                    module = TAG,
                    fields = mapOf("configId" to profile.configId, "inputBytes" to profile.contentBytes)
                )
                val digest = MessageDigest.getInstance("SHA-256")
                    .digest(profile.content.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                val profileDirectory = File(
                    tempDirectory ?: error("Hiddify temp directory is unavailable"),
                    "parsed-profiles"
                ).apply { check(isDirectory || mkdirs()) }
                val configFile = File(profileDirectory, "$digest.conf")
                val normalizedConfig = try {
                    coreParseConfig(profile.content, configFile.absolutePath, "", "", false)
                } catch (error: Throwable) {
                    runCatching { configFile.delete() }
                    DiagnosticLogger.error(
                        category = "ENGINE",
                        event = "HIDDIFY_PROFILE_PARSE_FAILED",
                        module = TAG,
                        error = error,
                        fields = mapOf("configId" to profile.configId, "inputBytes" to profile.contentBytes)
                    )
                    throw error
                }
                check(configFile.isFile && configFile.length() > 0L) {
                    "Hiddify profile parser did not persist the validated profile"
                }
                activeConfigFile = configFile
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = "HIDDIFY_PROFILE_PARSE_SUCCEEDED",
                    module = TAG,
                    fields = mapOf(
                        "configId" to profile.configId,
                        "inputBytes" to profile.contentBytes,
                        "parserResponseBytes" to normalizedConfig.toByteArray(Charsets.UTF_8).size
                    )
                )

                setCoreStoppedListener(stoppedListenerFor(generation))
                val statusBeforeStart = statusSequence
                withContext(Dispatchers.IO) {
                    coreStart(configFile.absolutePath, "")
                }
                check(generation == coreGeneration) { "Hiddify Core start was superseded by a stop request" }
                check(state == State.STARTING) {
                    "Hiddify Core stopped while its native Start call was in progress"
                }
                withTimeout(15_000L) {
                    while (statusSequence <= statusBeforeStart || lastCoreInfo?.core_state != CoreStates.STARTED) {
                        check(state == State.STARTING) { "Hiddify Core left STARTING before STARTED confirmation" }
                        delay(100L)
                    }
                }
                check(generation == coreGeneration && state == State.STARTING) {
                    "Hiddify Core start was superseded or stopped before readiness confirmation"
                }
                state = State.STARTED
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = "HIDDIFY_CORE_START_CONFIRMED",
                    module = TAG,
                    fields = mapOf(
                        "configId" to profile.configId,
                        "coreState" to (lastCoreInfo?.core_state?.name ?: "UNKNOWN"),
                        "startApi" to "NATIVE_FFI",
                    )
                )
                Log.i(TAG, "Hiddify Core native Start call returned")
            } catch (error: Throwable) {
                if (generation == coreGeneration) state = State.FAILED
                Log.e(TAG, "Hiddify Core start failed for profile id=${profile.configId}", error)
                DiagnosticLogger.error(
                    category = "ENGINE",
                    event = "HIDDIFY_CORE_START_FAILED",
                    module = TAG,
                    error = error,
                    fields = mapOf("configId" to profile.configId, "runtimeState" to state.name)
                )
                throw error
            }
        }
    }

    /**
     * Runs UrlTestActive and requires a fresh OutboundsInfo result for the root
     * selector. An accepted RPC without a fresh successful outbound result is
     * deliberately not considered a verified active data plane.
     */
    private suspend fun runOfficialActiveOutboundCheck(rpc: HiddifyCoreLifecycleRpc): OfficialOutboundCheck {
        val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stream = rpc.openOutboundInfoStream(streamScope)
        try {
            stream.begin()
            val initial = withTimeout(5_000L) { stream.responses.receive() }
            val initialInfo = HiddifyOutboundSelection.selected(initial)
                ?: return OfficialOutboundCheck(
                    false, null, null, "INITIAL_OUTBOUND_SNAPSHOT_UNAVAILABLE", false, "INCONCLUSIVE"
                )
            val response = withContext(Dispatchers.IO) { rpc.urlTestActiveBlocking() }
            if (response.code != ResponseCode.OK) {
                return OfficialOutboundCheck(false, initialInfo?.tag,
                    initialInfo.url_test_delay?.takeIf { HiddifyOutboundSelection.isValidUrlTestDelay(it) },
                    response.message, false, response.code.name)
            }
            val updated = withTimeoutOrNull(12_000L) {
                while (true) {
                    val candidate = HiddifyOutboundSelection.selected(stream.responses.receive())
                    if (HiddifyOutboundSelection.isFresh(initialInfo, candidate)) {
                        return@withTimeoutOrNull candidate
                    }
                }
                null
            }
            val delayMs = updated?.url_test_delay?.takeIf {
                HiddifyOutboundSelection.isValidUrlTestDelay(it)
            }
            val coreError = updated?.error?.takeIf { it.isNotBlank() }
            val outboundError = coreError ?: if (updated != null && delayMs == null) {
                HiddifyOutboundSelection.INVALID_URL_TEST_DELAY_REASON
            } else null
            val verified = updated != null && outboundError == null && delayMs != null
            val result = OfficialOutboundCheck(verified, updated?.tag, delayMs,
                outboundError, updated != null, response.code.name)
            DiagnosticLogger.record(category = "ACTIVE", event = "HIDDIFY_OFFICIAL_URL_TEST_RESULT",
                level = if (verified) "INFO" else "WARN", module = TAG,
                fields = mapOf("requestAccepted" to true, "updatedAfterRequest" to result.updatedAfterRequest,
                    "outboundTag" to result.outboundTag, "delayMs" to result.delayMs,
                    "outboundError" to result.error, "responseCode" to result.responseCode,
                    "verified" to result.verified))
            return result
        } finally {
            stream.cancel()
            streamScope.cancel()
        }
    }
    /** Apply a candidate profile in-place; require CoreInfoListener, TUN and URLTest verification. */
    suspend fun hotReload(profile: GoatHiddifyProfileInput): Boolean = processMutex.withLock {
        check(processOwner === this && state == State.STARTED) { "Hiddify runtime cannot hot-reload from state=$state" }
        val rpc = lifecycleRpc ?: error("Hiddify lifecycle RPC is unavailable")
        val tunWasEstablished = platform.isTunEstablished
        val previousFile = activeConfigFile
        val digest = MessageDigest.getInstance("SHA-256").digest(profile.content.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val directory = File(tempDirectory ?: error("Hiddify temp directory is unavailable"), "parsed-profiles")
            .apply { check(isDirectory || mkdirs()) }
        val configFile = File(directory, "$digest.conf")
        val normalized = coreParseConfig(profile.content, configFile.absolutePath, "", "", false)
        check(configFile.isFile && configFile.length() > 0L) { "Hiddify parser did not persist hot-reload profile" }
        val sequenceBefore = statusSequence
        val generation = ++coreGeneration
        state = State.RELOADING
        unexpectedStopGeneration = -1L
        setCoreStoppedListener(stoppedListenerFor(generation))
        DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_HOT_RELOAD_BEGIN", module = TAG,
            fields = mapOf("configId" to profile.configId, "profileSha256" to digest,
                "inputBytes" to profile.contentBytes, "parserResponseBytes" to normalized.toByteArray(Charsets.UTF_8).size,
                "coreStateBefore" to (lastCoreInfo?.core_state?.name ?: "UNKNOWN"),
                "tunWasEstablished" to tunWasEstablished, "generation" to generation))
        try {
            val response = withContext(Dispatchers.IO) { rpc.hotReloadBlocking(configFile.absolutePath, profile.configId) }
            check(response.message_type == MessageType.EMPTY || response.message_type == MessageType.ALREADY_STARTED) {
                "Hiddify HotReload rejected: ${response.message_type} ${response.message}"
            }
            check(response.core_state in setOf(CoreStates.STARTING, CoreStates.STARTED,
                CoreStates.WAITING, CoreStates.NO_AVAILABLE_PROXIES)) {
                "Hiddify HotReload returned unexpected Core state: ${response.core_state}"
            }
            withTimeout(15_000L) {
                while (statusSequence <= sequenceBefore || lastCoreInfo?.core_state != CoreStates.STARTED) {
                    check(state == State.RELOADING && generation == coreGeneration) { "Core left RELOADING or reload was superseded" }
                    delay(100L)
                }
            }
            check(platform.isTunEstablished == tunWasEstablished) { "HotReload changed Android TUN ownership" }
            state = State.STARTED
            val urlTest = runOfficialActiveOutboundCheck(rpc)
            check(urlTest.verified) {
                "Official active outbound test failed: tag=${urlTest.outboundTag} delayMs=${urlTest.delayMs} error=${urlTest.error} updated=${urlTest.updatedAfterRequest}"
            }
            check(state == State.STARTED && lastCoreInfo?.core_state == CoreStates.STARTED) {
                "Hiddify Core stopped after outbound verification and before profile commit"
            }
            activeConfigFile = configFile
            if (previousFile != null && previousFile != configFile) runCatching { previousFile.delete() }
            DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_HOT_RELOAD_SUCCEEDED", module = TAG,
                fields = mapOf("configId" to profile.configId, "profileSha256" to digest,
                    "coreState" to (lastCoreInfo?.core_state?.name ?: "UNKNOWN"),
                    "statusUpdatesObserved" to (statusSequence - sequenceBefore),
                    "tunPreserved" to (platform.isTunEstablished == tunWasEstablished),
                    "activeOutboundUrlTest" to urlTest.responseCode, "outboundTag" to urlTest.outboundTag,
                    "outboundDelayMs" to urlTest.delayMs, "outboundError" to urlTest.error,
                    "generation" to generation))
            true
        } catch (error: Throwable) {
            if (state == State.RELOADING) {
                // Preserve Stop eligibility unless CoreInfoListener actually confirmed STOPPED.
                state = if (lastCoreInfo?.core_state == CoreStates.STOPPED) State.FAILED else State.STARTED
            }
            DiagnosticLogger.error(category = "ENGINE", event = "HIDDIFY_HOT_RELOAD_FAILED", module = TAG, error = error,
                fields = mapOf("configId" to profile.configId, "profileSha256" to digest,
                    "runtimeState" to state.name, "coreState" to (lastCoreInfo?.core_state?.name ?: "UNKNOWN"),
                    "tunEstablished" to platform.isTunEstablished, "generation" to generation, "fallbackRequired" to true))
            runCatching { configFile.delete() }
            throw error
        }
    }

    /** Verify current profile using Hiddify's official Core URLTestActive API. */
    suspend fun verifyActiveOutbound(): Boolean = processMutex.withLock {
        if (state != State.STARTED || lifecycleRpc == null || !platform.isTunEstablished) return@withLock false
        val outbound = runOfficialActiveOutboundCheck(lifecycleRpc!!)
        val verified = outbound.verified && lastCoreInfo?.core_state == CoreStates.STARTED
        DiagnosticLogger.record(category = "ACTIVE", event = "HIDDIFY_OFFICIAL_ACTIVE_OUTBOUND_VERIFY",
            level = if (verified) "INFO" else "WARN", module = TAG,
            fields = mapOf("responseCode" to outbound.responseCode, "outboundTag" to outbound.outboundTag,
                "delayMs" to outbound.delayMs, "outboundError" to outbound.error,
                "updatedAfterRequest" to outbound.updatedAfterRequest,
                "coreState" to (lastCoreInfo?.core_state?.name ?: "UNKNOWN"),
                "tunEstablished" to platform.isTunEstablished, "verified" to verified))
        verified
    }
    /** Execute Core's native DownloadTest against the currently selected outbound. */
    suspend fun testDownloadSpeed(sizeBytes: Long): HiddifyCoreDownloadTestResult =
        processMutex.withLock {
            check(state == State.STARTED) { "Hiddify Core download test requires STARTED state, got $state" }
            val rpc = lifecycleRpc ?: error("Hiddify Core lifecycle RPC is unavailable")
            check(platform.isTunEstablished) { "Hiddify Core TUN is not established" }
            rpc.downloadTestAndAwait(sizeBytes)
        }

    /** Apply DNS/IP-family changes through Hiddify's live ChangeHiddifySettings RPC. */
    suspend fun applySettings(settingsJson: String) = processMutex.withLock {
        check(state == State.STARTED) { "Hiddify settings update requires STARTED state, got $state" }
        val listen = activeListenAddress ?: error("Hiddify Core settings listener is unavailable")
        withContext(Dispatchers.IO) { HiddifyCoreSettingsRpc.apply(listen, settingsJson) }
    }

    /** Subscribe to Hiddify Core's official live traffic/system counters. */
    fun openSystemInfoStream(scope: CoroutineScope): HiddifySystemInfoStream =
        (lifecycleRpc ?: error("Hiddify Core lifecycle RPC is unavailable"))
            .openSystemInfoStream(scope)

    /**
     * The Android service owns native Start/Stop, as Hiddify BoxService does.
     * cancelStart interrupts an in-flight native Start; Close is the final
     * teardown barrier before Android TUN resources may be released.
     */
    suspend fun stopAndClose() {
        val previousState = state
        if (previousState == State.NEW || previousState == State.CLOSED) return

        ++coreGeneration
        state = State.STOPPING
        runCatching { coreCancelStart() }
            .onFailure { Log.w(TAG, "Hiddify cancelStart returned an error", it) }

        processMutex.withLock {
            if (state == State.NEW || state == State.CLOSED) return
            check(processOwner === this) { "Hiddify process ownership changed unexpectedly" }

            if (previousState == State.STARTING || previousState == State.STARTED || previousState == State.RELOADING) {
                runCatching {
                    withContext(Dispatchers.IO) { coreStop() }
                }.onFailure {
                    // Close remains the final native teardown barrier, as in Hiddify BoxService.
                    Log.w(TAG, "Hiddify native Stop returned an error; attempting Core Close", it)
                }
            }
            runCatching { clearCoreStoppedListener() }
                .onFailure { Log.w(TAG, "Unable to clear Hiddify stopped listener", it) }

            statusStream?.cancel()
            statusJob?.cancelAndJoin()
            statusJob = null
            statusStream = null

            withContext(Dispatchers.IO) { coreClose(activeCloseMode) }
            platform.close()
            processOwner = null
            runCatching { activeConfigFile?.delete() }
            activeConfigFile = null
            tempDirectory = null
            lifecycleRpc = null
            activeListenAddress = null
            state = State.CLOSED
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "HIDDIFY_CORE_STOP_AND_CLOSE_CONFIRMED",
                module = TAG,
                fields = mapOf(
                    "previousState" to previousState.name,
                    "stopApi" to if (previousState == State.STARTING || previousState == State.STARTED || previousState == State.RELOADING) "NATIVE_FFI" else "NOT_REQUIRED",
                    "statusStreamState" to (lastCoreInfo?.core_state?.name ?: "UNKNOWN"),
                    "tunReleased" to !platform.isTunEstablished
                )
            )
            Log.i(TAG, "Hiddify Core reported STOPPED, closed and released platform resources")
        }
    }

    companion object {
        private const val TAG = "GoatHiddifyRuntime"
        private val processMutex = Mutex()
        @Volatile private var processOwner: GoatHiddifyCoreRuntime? = null
    }
}
