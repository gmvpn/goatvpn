package com.goatvpn.app.engine.hiddify

import android.app.ActivityManager
import android.content.Context
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.util.Log
import com.hiddify.core.CoreStoppedListener
import com.hiddify.core.SetupOptions
import com.hiddify.core.cancelStart as coreCancelStart
import com.hiddify.core.clearCoreStoppedListener
import com.hiddify.core.close as coreClose
import com.hiddify.core.setCoreStoppedListener
import com.hiddify.core.setup as coreSetup
import com.hiddify.core.setupWithPlatform as coreSetupWithPlatform
import com.hiddify.core.start as coreStart
import com.hiddify.core.stop as coreStop
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hiddify Core test runtime for the isolated :xray_test process.
 *
 * It never creates a TUN. The process is explicitly bound to a validated
 * physical Network, and Hiddify's default non-TUN profile mode exposes the
 * local mixed/SOCKS listener on 127.0.0.1:12334.
 */
internal class GoatHiddifyTestCore(context: Context, private val storageNamespace: String) {
    private val app = context.applicationContext
    private val vpnService = context as? VpnService
    private val connectivityManager =
        app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    @Volatile private var platform: GoatHiddifyPlatformInterface? = null

    data class Session internal constructor(
        val port: Int,
        val profileSha256: String
    )

    companion object {
        private const val TAG = "GoatHiddifyTestCore"
        private const val MIXED_PORT = 12334
        private const val MODE_OLD = 0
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
        val options = GoatHiddifySetupOptions.create(app, storageNamespace)
        val adapter = vpnService?.let { service ->
            GoatHiddifyPlatformInterface(
                vpnService = service,
                preferredPhysicalNetwork = { connectivityManager.boundNetworkForProcess },
                allowTun = false
            )
        }
        platform = adapter
        try {
            if (adapter != null) coreSetupWithPlatform(options, adapter) else coreSetup(options)
            setCoreStoppedListener(stoppedListener)
            setupComplete = true
        } catch (error: Throwable) {
            runCatching { clearCoreStoppedListener() }
            runCatching { coreClose(MODE_OLD) }
            runCatching { platform?.close() }
            platform = null
            setupComplete = false
            throw error
        }
    }

    fun start(rawProfile: String, network: Network): Session = synchronized(processLock) {
        require(rawProfile.isNotBlank()) { "Hiddify test profile is empty" }
        check(!poisoned) { "Previous Hiddify test Core shutdown is unconfirmed" }
        check(!activeSession) { "A Hiddify test session is already active" }
        check(!isSocksReady(MIXED_PORT)) { "Hiddify test mixed port $MIXED_PORT is already occupied" }
        check(connectivityManager.bindProcessToNetwork(network)) {
            "Unable to bind isolated Hiddify test process to selected physical Network"
        }

        try {
            setupLocked()
        } catch (error: Throwable) {
            connectivityManager.bindProcessToNetwork(null)
            throw error
        }
        coreStopped.set(false)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(rawProfile.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "HIDDIFY_TEST_CORE_START_BEGIN",
            module = TAG,
            fields = mapOf(
                "profileSha256" to digest,
                "profileChars" to rawProfile.length,
                "networkHandle" to network.networkHandle,
                "mixedPort" to MIXED_PORT,
                "tunEnabled" to false
            )
        )

        try {
            // Hiddify's pinned parser is the single input path for links,
            // Xray JSON, Clash YAML, sing-box JSON and supported subscriptions.
            // DefaultHiddifyOptions uses EnableTun=false and MixedPort=12334.
            coreStart("", rawProfile)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            while (System.nanoTime() < deadline) {
                check(!coreStopped.get()) { "Hiddify test Core stopped during startup" }
                check(isBoundTo(network)) { "Selected physical Network binding changed during Hiddify startup" }
                if (isSocksReady(MIXED_PORT)) {
                    activeSession = true
                    DiagnosticLogger.record(
                        category = "ENGINE",
                        event = "HIDDIFY_TEST_CORE_READY",
                        module = TAG,
                        fields = mapOf(
                            "profileSha256" to digest,
                            "networkHandle" to network.networkHandle,
                            "port" to MIXED_PORT,
                            "tunEnabled" to false
                        )
                    )
                    return Session(MIXED_PORT, digest)
                }
                Thread.sleep(100L)
            }
            throw IllegalStateException("Hiddify test SOCKS listener did not become ready on $MIXED_PORT")
        } catch (error: Throwable) {
            DiagnosticLogger.error(
                category = "ENGINE",
                event = "HIDDIFY_TEST_CORE_START_FAILED",
                module = TAG,
                error = error,
                fields = mapOf("profileSha256" to digest, "networkHandle" to network.networkHandle)
            )
            runCatching { coreCancelStart() }
            val stopOk = runCatching { coreStop() }.isSuccess
            val closeOk = runCatching { coreClose(MODE_OLD) }.isSuccess
            runCatching { clearCoreStoppedListener() }
            runCatching { platform?.close() }
            platform = null
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline && isSocksReady(MIXED_PORT)) Thread.sleep(100L)
            val listenerClosed = !isSocksReady(MIXED_PORT)
            poisoned = !(stopOk && closeOk && listenerClosed)
            activeSession = false
            setupComplete = false
            connectivityManager.bindProcessToNetwork(null)
            if (poisoned) {
                Log.e(TAG, "HIDDIFY_TEST_START_CLEANUP_UNCONFIRMED stop=$stopOk close=$closeOk listenerClosed=$listenerClosed")
            }
            throw error
        }
    }

    fun stop(session: Session): Boolean = synchronized(processLock) {
        runCatching { coreCancelStart() }
        var stopOk = false
        try {
            coreStop()
            stopOk = true
        } catch (error: Throwable) {
            DiagnosticLogger.error(category = "ENGINE", event = "HIDDIFY_TEST_STOP_FAILED", module = TAG, error = error)
        }
        val closeOk = runCatching { coreClose(MODE_OLD) }
            .onFailure { DiagnosticLogger.error(category = "ENGINE", event = "HIDDIFY_TEST_CLOSE_FAILED", module = TAG, error = it) }
            .isSuccess
        runCatching { clearCoreStoppedListener() }
        runCatching { platform?.close() }
        platform = null
        activeSession = false
        setupComplete = false
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (System.nanoTime() < deadline && isSocksReady(session.port)) Thread.sleep(100L)
        val listenerClosed = !isSocksReady(session.port)
        val stopped = stopOk && closeOk && listenerClosed
        poisoned = !stopped
        connectivityManager.bindProcessToNetwork(null)
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "HIDDIFY_TEST_CORE_STOP_VERIFIED",
            level = if (stopped) "INFO" else "ERROR",
            module = TAG,
            fields = mapOf(
                "profileSha256" to session.profileSha256,
                "stopCall" to stopOk,
                "closeCall" to closeOk,
                "listenerClosed" to listenerClosed,
                "stopped" to stopped
            )
        )
        stopped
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
