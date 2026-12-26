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
import com.gmvpn.engine.hiddify.HiddifyCoreStatusStream
import com.gmvpn.engine.hiddify.HiddifyCoreSettingsRpc
import com.hiddify.core.api.v2.hcore.CoreInfoResponse
import com.hiddify.core.api.v2.hcore.CoreStates
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Serialized lifecycle boundary for the process-global pinned Hiddify Core.
 *
 * The production Android VPN follows Hiddify Next's managed BoxService:
 * Setup/Start/Stop/Close use native FFI, while CoreInfoListener reports the
 * Core's internal state over the background gRPC control channel.
 */
internal class GoatHiddifyCoreRuntime(
    private val platform: GoatHiddifyPlatformInterface,
    private val closeMode: Int = GoatHiddifySetupOptions.MODE_OLD,
    private val onCoreStopped: (messageType: Int, message: String) -> Unit = { _, _ -> },
) {
    private enum class State { NEW, SET_UP, STARTING, STARTED, FAILED, STOPPING, CLOSED }

    @Volatile private var state: State = State.NEW
    @Volatile private var coreGeneration: Long = 0L
    @Volatile private var activeCloseMode: Int = closeMode
    @Volatile private var startSawStarting: Boolean = false
    @Volatile private var unexpectedStopGeneration: Long = -1L

    private var tempDirectory: File? = null
    private var activeConfigFile: File? = null
    private var lifecycleRpc: HiddifyCoreLifecycleRpc? = null
    private var statusStream: HiddifyCoreStatusStream? = null
    private var statusJob: Job? = null
    private val statusScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var firstStatus = CompletableDeferred<CoreInfoResponse>()

    @Volatile private var lastCoreInfo: CoreInfoResponse? = null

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
                withContext(Dispatchers.IO) {
                    coreStart(configFile.absolutePath, "")
                }
                check(generation == coreGeneration) { "Hiddify Core start was superseded by a stop request" }
                check(state == State.STARTING) {
                    "Hiddify Core stopped while its native Start call was in progress"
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

            if (previousState == State.STARTING || previousState == State.STARTED) {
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
            state = State.CLOSED
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "HIDDIFY_CORE_STOP_AND_CLOSE_CONFIRMED",
                module = TAG,
                fields = mapOf(
                    "previousState" to previousState.name,
                    "stopApi" to if (previousState == State.STARTING || previousState == State.STARTED) "NATIVE_FFI" else "NOT_REQUIRED",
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
