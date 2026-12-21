package com.goatvpn.app.engine

import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import org.json.JSONObject
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dedicated sing-box runtime for automated config tests.
 *
 * This service MUST remain in :singbox_test. It never opens a TUN: the
 * caller supplies a test-only loopback SOCKS inbound in configJson and owns
 * the HTTP/download measurements. The production VPN runtime remains in
 * :singbox_engine, and Xray remains in :xray_test.
 */
class SingBoxReserveRuntimeService : Service() {
    companion object {
        private const val TAG = "GoatVPN-SingBoxReserve"
        private const val ENGINE_VERSION = "1.14.9"
        private val setupLock = Any()
        @Volatile private var setupComplete = false

        private fun defaultValue(type: Class<*>): Any? = when (type) {
            java.lang.Boolean.TYPE -> false
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            java.lang.Short.TYPE -> 0.toShort()
            java.lang.Byte.TYPE -> 0.toByte()
            java.lang.Character.TYPE -> 0.toChar()
            else -> null
        }
    }

    private val lock = Any()
    private var server: CommandServer? = null
    private var running = false

    private val binder = object : ISingBoxTestEngine.Stub() {
        override fun startTest(configJson: String, host: ISingBoxVpnHost) =
            startRuntime(configJson, host)
        override fun stopTest(): Boolean = stopRuntime()
        override fun isTestRunning(): Boolean = synchronized(lock) { running }
        override fun engineVersion(): String = runCatching { Libbox.version() }.getOrDefault(ENGINE_VERSION)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun ensureSetup() {
        if (setupComplete) return
        synchronized(setupLock) {
            if (setupComplete) return
            val base = File(filesDir, "singbox-reserve").apply { mkdirs() }
            val work = File(filesDir, "singbox-reserve-work").apply { mkdirs() }
            val temp = File(cacheDir, "singbox-reserve").apply { mkdirs() }
            val info = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            val version = info.versionName ?: "1.0"
            Libbox.setup(SetupOptions().apply {
                basePath = base.absolutePath
                workingPath = work.absolutePath
                tempPath = temp.absolutePath
                fixAndroidStack = false
                commandServerListenPort = 0
                commandServerSecret = ""
                logMaxLines = 1500L
                debug = false
                crashReportSource = "GoatVPN-SingBox-Reserve"
                appVersion = version
                appMarketingVersion = version
                oomKillerEnabled = false
                oomKillerDisabled = true
                oomMemoryLimit = 0L
                powerReportEnabled = false
                platformMetadata = JSONObject().apply {
                    put("os", "Android " + Build.VERSION.RELEASE)
                    put("sdk", Build.VERSION.SDK_INT)
                    put("device", Build.MANUFACTURER + "/" + Build.MODEL)
                    put("role", "isolated-reserve-health")
                }.toString()
            })
            setupComplete = true
            Log.i(TAG, "SINGBOX_RESERVE_SETUP_OK version=$ENGINE_VERSION pid=${android.os.Process.myPid()}")
        }
    }

    private fun startRuntime(configJson: String, host: ISingBoxVpnHost) {
        require(configJson.isNotBlank()) { "sing-box test config is empty" }
        val config = JSONObject(configJson)
        val inbounds = config.optJSONArray("inbounds")
            ?: throw IllegalArgumentException("sing-box test config has no inbounds")
        val hasLoopbackSocks = (0 until inbounds.length()).any { index ->
            val inbound = inbounds.optJSONObject(index) ?: return@any false
            inbound.optString("type") == "socks" &&
                inbound.optString("listen") in setOf("127.0.0.1", "localhost") &&
                inbound.optInt("listen_port") in 1..65535
        }
        require(hasLoopbackSocks) { "test config must expose a loopback SOCKS inbound" }
        require((0 until inbounds.length()).none {
            inbounds.optJSONObject(it)?.optString("type") == "tun"
        }) { "isolated sing-box test runtime must never create a TUN inbound" }

        synchronized(lock) {
            check(server == null) { "sing-box test runtime is already allocated" }
            ensureSetup()
            val next = Libbox.newCommandServer(commandHandler(host), platformInterface(host))
            var startupStage = "COMMAND_SERVER_START"
            try {
                Log.i(TAG, "SINGBOX_RESERVE_COMMAND_SERVER_START_BEGIN")
                next.start()
                startupStage = "CONFIG_CHECK"
                Log.i(TAG, "SINGBOX_RESERVE_CONFIG_CHECK_BEGIN")
                try {
                    Libbox.checkConfig(configJson)
                } catch (error: Throwable) {
                    Log.e(TAG, "SINGBOX_STRUCTURAL_CONFIG_REJECTION stage=CONFIG_CHECK", error)
                    throw IllegalStateException(
                        "SINGBOX_STRUCTURAL_CONFIG_REJECTION: Libbox.checkConfig rejected the generated sing-box config",
                        error
                    )
                }
                Log.i(TAG, "SINGBOX_RESERVE_CONFIG_CHECK_OK version=${Libbox.version()}")
                startupStage = "SERVICE_START"
                val overrides = OverrideOptions().apply {
                    autoRedirect = false
                    includePackage = emptyStringIterator()
                    excludePackage = emptyStringIterator()
                }
                next.startOrReloadService(configJson, overrides)
                server = next
                running = true
                Log.i(TAG, "SINGBOX_RESERVE_RUNTIME_RUNNING version=${Libbox.version()}")
            } catch (error: Throwable) {
                runCatching { next.closeService() }
                runCatching { next.close() }
                running = false
                server = null
                Log.e(TAG, "SINGBOX_RESERVE_START_FAILED stage=$startupStage", error)
                val prefix = if (startupStage == "CONFIG_CHECK") {
                    "SINGBOX_STRUCTURAL_CONFIG_REJECTION"
                } else {
                    "SINGBOX_RUNTIME_START_FAILURE"
                }
                throw IllegalStateException("$prefix stage=$startupStage: ${error.message}", error)
            }
        }
    }

    private fun stopRuntime(): Boolean = synchronized(lock) {
        val current = server ?: return@synchronized true
        var serviceClosed = false
        var serverClosed = false
        try {
            current.closeService()
            serviceClosed = true
        } catch (error: Throwable) {
            Log.e(TAG, "SINGBOX_RESERVE_CLOSE_SERVICE_FAILED", error)
        }
        try {
            current.close()
            serverClosed = true
        } catch (error: Throwable) {
            Log.e(TAG, "SINGBOX_RESERVE_CLOSE_SERVER_FAILED", error)
        }
        if (serviceClosed && serverClosed) {
            server = null
            running = false
            Log.i(TAG, "SINGBOX_RESERVE_STOP_CONFIRMED")
            true
        } else {
            running = true
            false
        }
    }

    private fun platformInterface(host: ISingBoxVpnHost): PlatformInterface {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "usePlatformAutoDetectInterfaceControl" -> true
                "autoDetectInterfaceControl" -> {
                    val fd = (args?.firstOrNull() as? Number)?.toInt()
                        ?: throw IllegalStateException("sing-box protect callback omitted socket fd")
                    val socket = ParcelFileDescriptor.fromFd(fd)
                    val protected = try { host.protectSocket(socket) } finally {
                        runCatching { socket.close() }
                    }
                    if (!protected) throw IllegalStateException("VpnService.protect() rejected sing-box test socket fd=$fd")
                    null
                }
                "openTun" -> throw UnsupportedOperationException("sing-box test runtime must not open TUN")
                "getInterfaces" -> emptyNetworkInterfaceIterator()
                "startDefaultInterfaceMonitor", "closeDefaultInterfaceMonitor", "clearDNSCache",
                "registerMyInterface", "closeNeighborMonitor", "startNeighborMonitor",
                "sendNotification", "cancelNotification" -> null
                "underNetworkExtension", "underAppStore", "includeAllNetworks",
                "usePlatformShell", "usePlatformBridge", "useProcFS" -> false
                "readWIFIState" -> Libbox.newWIFIState("", "")
                "localDNSTransport" -> null
                "tailscaleHostname" -> "GoatVPN-Test"
                "findConnectionOwner" -> throw UnsupportedOperationException("Connection owner lookup is disabled")
                "checkPlatformShell", "openShellSession", "lookupUser", "lookupSFTPServer",
                "readSystemSSHHostKey", "createBridge" ->
                    throw UnsupportedOperationException("Unused sing-box test platform callback: ${method.name}")
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxReservePlatform"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            PlatformInterface::class.java.classLoader,
            arrayOf(PlatformInterface::class.java),
            handler
        ) as PlatformInterface
    }

    private fun commandHandler(host: ISingBoxVpnHost): CommandServerHandler {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "getSystemProxyStatus" -> SystemProxyStatus().apply { available = false; enabled = false }
                "connectSSHAgent" -> -1
                "writeDebugMessage" -> {
                    val message = args?.firstOrNull()?.toString().orEmpty()
                    val safe = message
                        .replace(Regex("(?i)(password|secret|uuid|token|private[_-]?key)(\\s*[=:]\\s*)[^\\s,;]+"), "$1$2[REDACTED]")
                        .take(2000)
                    Log.d(TAG, safe)
                    runCatching { host.recordEngineLog("DEBUG", safe) }
                    null
                }
                "serviceStop", "serviceReload", "setSystemProxyEnabled", "triggerNativeCrash" -> null
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxReserveCommandHandler"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            CommandServerHandler::class.java.classLoader,
            arrayOf(CommandServerHandler::class.java),
            handler
        ) as CommandServerHandler
    }

    private fun emptyNetworkInterfaceIterator(): NetworkInterfaceIterator {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "hasNext" -> false
                "next" -> null
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxReserveEmptyInterfaces"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            NetworkInterfaceIterator::class.java.classLoader,
            arrayOf(NetworkInterfaceIterator::class.java),
            handler
        ) as NetworkInterfaceIterator
    }

    private fun emptyStringIterator(): StringIterator {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "len" -> 0
                "hasNext" -> false
                "next" -> ""
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxReserveEmptyStrings"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            StringIterator::class.java.classLoader,
            arrayOf(StringIterator::class.java),
            handler
        ) as StringIterator
    }

    override fun onDestroy() {
        stopRuntime()
        super.onDestroy()
    }
}
