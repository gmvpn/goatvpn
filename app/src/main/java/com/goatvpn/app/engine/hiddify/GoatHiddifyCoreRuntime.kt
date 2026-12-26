package com.goatvpn.app.engine.hiddify

import android.util.Log
import com.hiddify.core.redirectStderr as coreRedirectStderr
import com.goatvpn.app.DiagnosticLogger
import com.hiddify.core.CoreStoppedListener
import com.hiddify.core.SetupOptions
import com.hiddify.core.cancelStart as coreCancelStart
import com.hiddify.core.clearCoreStoppedListener
import com.hiddify.core.close as coreClose
import com.hiddify.core.setCoreStoppedListener
import com.hiddify.core.setupWithPlatform
import com.hiddify.core.parseConfig as coreParseConfig
import com.hiddify.core.start as coreStart
import com.hiddify.core.stop as coreStop
import com.hiddify.core.setRuntimeOptions as coreSetRuntimeOptions
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serialized lifecycle boundary for the process-global pinned Hiddify Core.
 *
 * GoatVpnService owns this runtime through GoatHiddifyEngineSession. The
 * process-global lifecycle is serialized, and the platform/TUN resources are
 * retained until the Core close invocation has returned.
 * Isolated test and Probe processes use their own non-TUN Hiddify runtimes.
 */
internal class GoatHiddifyCoreRuntime(
    private val platform: GoatHiddifyPlatformInterface,
    private val closeMode: Int = GoatHiddifySetupOptions.MODE_OLD,
    private val onCoreStopped: (messageType: Int, message: String) -> Unit = { _, _ -> },
) {
    private enum class State { NEW, SET_UP, STARTED, FAILED, CLOSED }

    @Volatile
    private var state: State = State.NEW

    private var tempDirectory: File? = null
    private var activeConfigFile: File? = null

    private val stoppedListener = object : CoreStoppedListener {
        override fun onCoreStopped(messageType: Int, message: String) {
            Log.w(TAG, "Hiddify Core stopped: type=$messageType message=$message")
            runCatching { onCoreStopped(messageType, message) }
                .onFailure { Log.e(TAG, "Core-stopped callback failed", it) }
        }
    }

    /**
     * Setup and listener registration are one critical section. Hiddify Core
     * is process-global, so the lock is shared by every wrapper instance.
     */
    suspend fun setup(options: SetupOptions) {
        processMutex.withLock {
            check(state == State.NEW || state == State.CLOSED) {
                "Hiddify runtime cannot setup from state=$state"
            }
            check(processOwner == null || processOwner === this) {
                "Another Hiddify Core runtime already owns this process"
            }
            processOwner = this
            state = State.FAILED
            try {
                tempDirectory = File(options.tempDir).apply {
                    check(isDirectory || mkdirs()) { "Unable to create Hiddify profile temp directory" }
                }
                // Match Hiddify Next: process-wide Go runtime properties must be set before
                // the first call into the native Core library.
                GoatHiddifyCoreEnvironment.initialize()
                runCatching { coreRedirectStderr(java.io.File(options.workingDir, "stderr.log").absolutePath) }
                    .onFailure { Log.w(TAG, "Unable to redirect Hiddify Core stderr", it) }
                // Production VPN owns the TUN; no loopback mixed proxy is exposed.
                coreSetRuntimeOptions(true, 0, 16756)
                setupWithPlatform(options, platform)
                setCoreStoppedListener(stoppedListener)
                state = State.SET_UP
                Log.i(TAG, "Hiddify Core setup completed")
            } catch (error: Throwable) {
                runCatching { clearCoreStoppedListener() }
                val coreClosed = runCatching { coreClose(closeMode) }.isSuccess
                if (coreClosed) {
                    runCatching { platform.close() }
                    processOwner = null
                    state = State.NEW
                } else {
                    // Keep the process owner and TUN descriptor: Core teardown was not confirmed.
                    state = State.FAILED
                }
                throw error
            }
        }
    }

    /**
     * Start is serialized with setup/stop. Normalize the profile with
     * Hiddify's parser first; pinned Start() itself only reads sing-box JSON.
     * stop() calls cancelStart() before waiting for this lock.
     */
    suspend fun start(profile: GoatHiddifyProfileInput) {
        processMutex.withLock {
            check(processOwner === this && state == State.SET_UP) {
                "Hiddify runtime cannot start from state=$state"
            }
            try {
                Log.i(
                    TAG,
                    "Starting Hiddify Core profile id=${profile.configId} " +
                        "protocol=${profile.protocol} bytes=${profile.contentBytes}"
                )
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = "HIDDIFY_PROFILE_PARSE_BEGIN",
                    module = TAG,
                    fields = mapOf("configId" to profile.configId, "inputBytes" to profile.contentBytes)
                )
                val digest = MessageDigest.getInstance("SHA-256")
                    .digest(profile.content.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                val profileDirectory = File(tempDirectory ?: error("Hiddify temp directory is unavailable"), "parsed-profiles")
                    .apply { check(isDirectory || mkdirs()) }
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
                coreStart(activeConfigFile!!.absolutePath, "")
                state = State.STARTED
                Log.i(TAG, "Hiddify Core start call returned")
            } catch (error: Throwable) {
                state = State.FAILED
                Log.e(
                    TAG,
                    "Hiddify Core start failed for profile id=${profile.configId}; " +
                        "TUN retained until shutdown",
                    error
                )
                throw error
            }
        }
    }

    /**
     * Cancellation is deliberately outside processMutex: a concurrent start
     * may be blocked inside the native call and needs cancelStart to release it.
     */
    suspend fun stopAndClose() {
        if (state == State.SET_UP || state == State.STARTED || state == State.FAILED) {
            runCatching { coreCancelStart() }
                .onFailure { Log.w(TAG, "Hiddify cancelStart returned an error", it) }
        }

        processMutex.withLock {
            if (state == State.NEW || state == State.CLOSED) return
            check(processOwner === this) { "Hiddify process ownership changed unexpectedly" }

            if (state == State.STARTED || state == State.FAILED) {
                runCatching { coreStop() }
                    .onFailure { Log.w(TAG, "Hiddify stop returned an error; close will still be attempted", it) }
            }

            runCatching { clearCoreStoppedListener() }
                .onFailure { Log.w(TAG, "Unable to clear Hiddify stopped listener", it) }
            val coreCloseResult = runCatching { coreClose(closeMode) }
            if (coreCloseResult.isFailure) {
                Log.e(TAG, "Hiddify Core close invocation failed; retaining platform/TUN resources",
                    coreCloseResult.exceptionOrNull())
                throw coreCloseResult.exceptionOrNull()!!
            }

            // Only release the TUN after the process-global Core close returned successfully.
            runCatching { platform.close() }
                .onFailure { Log.e(TAG, "Unable to release Hiddify platform/TUN resources", it) }
            processOwner = null
            runCatching { activeConfigFile?.delete() }
            activeConfigFile = null
            tempDirectory = null
            state = State.CLOSED
            Log.i(TAG, "Hiddify Core close call returned; platform resources released")
        }
    }

    companion object {
        private const val TAG = "GoatHiddifyRuntime"
        private val processMutex = Mutex()

        @Volatile
        private var processOwner: GoatHiddifyCoreRuntime? = null
    }
}
