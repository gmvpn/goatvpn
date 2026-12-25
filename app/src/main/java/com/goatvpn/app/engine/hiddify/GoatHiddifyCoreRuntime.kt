package com.goatvpn.app.engine.hiddify

import android.util.Log
import com.hiddify.core.CoreStoppedListener
import com.hiddify.core.PlatformInterface
import com.hiddify.core.SetupOptions
import com.hiddify.core.cancelStart as coreCancelStart
import com.hiddify.core.clearCoreStoppedListener
import com.hiddify.core.close as coreClose
import com.hiddify.core.setCoreStoppedListener
import com.hiddify.core.setupWithPlatform
import com.hiddify.core.start as coreStart
import com.hiddify.core.stop as coreStop
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serialized lifecycle boundary for the process-global pinned Hiddify Core.
 *
 * This wrapper is intentionally not wired into GoatVpnService yet. It provides
 * a single owner and safe teardown ordering before the production engine switch.
 * Probe must not instantiate this runtime in another service/process until its
 * process-isolation design has been implemented and verified.
 */
internal class GoatHiddifyCoreRuntime(
    private val platform: AutoCloseable,
    private val closeMode: Int,
    private val onCoreStopped: (messageType: Int, message: String) -> Unit = { _, _ -> },
) {
    private enum class State { NEW, SET_UP, STARTED, FAILED, CLOSED }

    @Volatile
    private var state: State = State.NEW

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
    suspend fun setup(options: SetupOptions, platformInterface: PlatformInterface) {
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
                setupWithPlatform(options, platformInterface)
                setCoreStoppedListener(stoppedListener)
                state = State.SET_UP
                Log.i(TAG, "Hiddify Core setup completed")
            } catch (error: Throwable) {
                runCatching { clearCoreStoppedListener() }
                runCatching { coreClose(closeMode) }
                processOwner = null
                state = State.NEW
                throw error
            }
        }
    }

    /**
     * The start call is serialized with setup/stop. stop() calls cancelStart()
     * before waiting for this lock, matching Hiddify Android's cancellation path.
     */
    suspend fun start() {
        processMutex.withLock {
            check(processOwner === this && state == State.SET_UP) {
                "Hiddify runtime cannot start from state=$state"
            }
            try {
                coreStart("", "")
                state = State.STARTED
                Log.i(TAG, "Hiddify Core start completed")
            } catch (error: Throwable) {
                state = State.FAILED
                Log.e(TAG, "Hiddify Core start failed; TUN retained until shutdown", error)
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

            var closeConfirmed = false
            try {
                if (state == State.STARTED || state == State.FAILED) {
                    coreStop()
                }
            } finally {
                // Stop notifications are no longer relevant once teardown begins.
                runCatching { clearCoreStoppedListener() }
                    .onFailure { Log.w(TAG, "Unable to clear Hiddify stopped listener", it) }
                // close(mode) tears down the process-global Core and its gRPC resources.
                coreClose(closeMode)
                closeConfirmed = true
            }

            if (closeConfirmed) {
                runCatching { platform.close() }
                    .onFailure { Log.e(TAG, "Unable to release Hiddify platform/TUN resources", it) }
                processOwner = null
                state = State.CLOSED
                Log.i(TAG, "Hiddify Core closed; platform resources released")
            }
        }
    }

    companion object {
        private const val TAG = "GoatHiddifyRuntime"
        private val processMutex = Mutex()

        @Volatile
        private var processOwner: GoatHiddifyCoreRuntime? = null
    }
}
