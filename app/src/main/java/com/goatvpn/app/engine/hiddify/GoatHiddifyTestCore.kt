package com.goatvpn.app.engine.hiddify

import android.content.Context
import com.hiddify.core.redirectStderr as coreRedirectStderr
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.goatvpn.app.DiagnosticLogger
import com.goatvpn.app.BuildConfig
import com.gmvpn.engine.hiddify.HiddifyCoreSettingsRpc
import com.gmvpn.engine.hiddify.HiddifyGrpcEndpoint
import com.gmvpn.engine.hiddify.HiddifySettingsPayload
import com.hiddify.core.CoreStoppedListener
import com.hiddify.core.cancelStart as coreCancelStart
import com.hiddify.core.clearCoreStoppedListener
import com.hiddify.core.close as coreClose
import com.hiddify.core.setCoreStoppedListener
import com.hiddify.core.setupWithPlatform as coreSetupWithPlatform
import com.hiddify.core.start as coreStart
import com.hiddify.core.parseConfig as coreParseConfig
import com.hiddify.core.stop as coreStop
import com.hiddify.core.setRuntimeOptions as coreSetRuntimeOptions
import java.net.InetSocketAddress
import java.net.Socket
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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

    data class Session internal constructor(
        val port: Int,
        val profileSha256: String,
        val configPath: String
    )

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
            val reply = HiddifyCoreSettingsRpc.apply(options.listen, settings)
            check(reply.messageType.name == "EMPTY") {
                "Hiddify rejected test settings: ${reply.messageType} ${reply.message}"
            }
            setCoreStoppedListener(stoppedListener)
            setupComplete = true
        } catch (error: Throwable) {
            runCatching { clearCoreStoppedListener() }
            runCatching { coreClose(MODE_GRPC_BACKGROUND_INSECURE) }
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
        check(!isSocksReady(mixedPort)) { "Hiddify test mixed port $mixedPort is already occupied" }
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
            coreStart(configFile.absolutePath, "")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            while (System.nanoTime() < deadline) {
                check(!coreStopped.get()) { "Hiddify test Core stopped during startup" }
                check(isBoundTo(network)) { "Selected physical Network binding changed during Hiddify startup" }
                if (isSocksReady(mixedPort)) {
                    activeSession = true
                    DiagnosticLogger.record(
                        category = "ENGINE",
                        event = "HIDDIFY_TEST_CORE_READY",
                        module = TAG,
                        fields = mapOf(
                            "profileSha256" to digest,
                            "networkHandle" to network.networkHandle,
                            "port" to mixedPort,
                            "tunEnabled" to false
                        )
                    )
                    return Session(mixedPort, digest, configFile.absolutePath)
                }
                Thread.sleep(100L)
            }
            throw IllegalStateException("Hiddify test SOCKS listener did not become ready on $mixedPort")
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
            val closeOk = runCatching { coreClose(MODE_GRPC_BACKGROUND_INSECURE) }.isSuccess
            runCatching { clearCoreStoppedListener() }
            runCatching { platform?.close() }
            platform = null
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline && isSocksReady(mixedPort)) Thread.sleep(100L)
            val listenerClosed = !isSocksReady(mixedPort)
            if (stopOk && closeOk && listenerClosed) runCatching { configFile.delete() }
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
        val closeOk = runCatching { coreClose(MODE_GRPC_BACKGROUND_INSECURE) }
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
        if (stopped) {
            runCatching { File(session.configPath).delete() }
            tempDirectory = null
        }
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
