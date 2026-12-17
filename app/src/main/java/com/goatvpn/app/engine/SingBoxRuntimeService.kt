package com.goatvpn.app.engine

import android.app.Service
import android.content.Intent
import android.content.pm.PackageInfo
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.CommandStatus
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.newCommandClient
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import org.json.JSONObject
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

/**
 * Owns the sing-box Go runtime in :singbox_engine.
 * TUN creation and VpnService.protect() remain owned by GoatVpnService and
 * are reached only through the narrow Binder host API.
 */
class SingBoxRuntimeService : Service() {
    companion object {
        private const val TAG = "GoatVPN-SingBox"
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
    private var commandServer: CommandServer? = null
    private var statusClient: CommandClient? = null
    private var trafficSnapshot = longArrayOf(0L, 0L, 0L, 0L, 0L)
    private var running = false

    private val binder = object : ISingBoxEngine.Stub() {
        override fun start(configJson: String, host: ISingBoxVpnHost) {
            startRuntime(configJson, host)
        }
        override fun stop(): Boolean = stopRuntime()
        override fun isRunning(): Boolean = synchronized(lock) { running }
        override fun engineVersion(): String =
            runCatching { Libbox.version() }.getOrDefault(ENGINE_VERSION)
        override fun trafficStats(): LongArray = synchronized(lock) { trafficSnapshot.copyOf() }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun ensureSetup() {
        if (setupComplete) return
        synchronized(setupLock) {
            if (setupComplete) return
            val base = File(filesDir, "singbox").apply { mkdirs() }
            val work = File(filesDir, "singbox-work").apply { mkdirs() }
            val temp = File(cacheDir, "singbox").apply { mkdirs() }
            val packageInfo = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            val appVersion = packageInfo.versionName ?: "1.0"
            val options = SetupOptions().apply {
                basePath = base.absolutePath
                workingPath = work.absolutePath
                tempPath = temp.absolutePath
                fixAndroidStack = false
                commandServerListenPort = 0
                commandServerSecret = ""
                logMaxLines = 2000L
                debug = false
                crashReportSource = "GoatVPN"
                this.appVersion = appVersion
                appMarketingVersion = appVersion
                oomKillerEnabled = false
                oomKillerDisabled = true
                oomMemoryLimit = 0L
                powerReportEnabled = false
                platformMetadata = JSONObject().apply {
                    put("os", "Android " + Build.VERSION.RELEASE)
                    put("sdk", Build.VERSION.SDK_INT)
                    put("device", Build.MANUFACTURER + "/" + Build.MODEL)
                }.toString()
            }
            Libbox.setup(options)
            setupComplete = true
            Log.i(TAG, "LIBBOX_SETUP_OK version=" + ENGINE_VERSION + " pid=" + android.os.Process.myPid())
        }
    }

    private fun startRuntime(configJson: String, host: ISingBoxVpnHost) {
        require(configJson.isNotBlank()) { "sing-box config is empty" }
        synchronized(lock) {
            check(commandServer == null) { "sing-box runtime is already allocated" }
            ensureSetup()
            val server = Libbox.newCommandServer(commandHandler(host), platformInterface(host))
            try {
                Log.i(TAG, "SINGBOX_COMMAND_SERVER_START_BEGIN")
                server.start()
                Log.i(TAG, "SINGBOX_CONFIG_CHECK_BEGIN")
                Libbox.checkConfig(configJson)
                Log.i(TAG, "SINGBOX_CONFIG_CHECK_OK version=" + Libbox.version())
                val overrides = OverrideOptions().apply {
                    autoRedirect = false
                    includePackage = emptyStringIterator()
                    excludePackage = emptyStringIterator()
                }
                Log.i(TAG, "SINGBOX_SERVICE_START_BEGIN")
                server.startOrReloadService(configJson, overrides)
                commandServer = server
                running = true
                Log.i(TAG, "SINGBOX_SERVICE_RUNNING version=" + Libbox.version())
            } catch (error: Throwable) {
                val failedClient = statusClient
                statusClient = null
                if (failedClient != null) {
                    Thread({ runCatching { failedClient.disconnect() } }, "GoatVPN-SingBox-StatusStop").start()
                }
                commandServer = null
                running = false
                runCatching { server.closeService() }
                runCatching { server.close() }
                Log.e(TAG, "SINGBOX_START_FAILED type=" + error.javaClass.simpleName, error)
                throw IllegalStateException("sing-box failed to start: " + (error.message ?: error.javaClass.simpleName), error)
            }
        }
        // CommandClient.connect() performs a blocking local handshake. Run it
        // off the Binder call while the VPN engine is already live.
        runCatching { startStatusClient() }
            .onFailure { Log.e(TAG, "SINGBOX_STATUS_CLIENT_START_FAILED", it) }
    }

    private fun startStatusClient() {
        val handler = Proxy.newProxyInstance(
            CommandClientHandler::class.java.classLoader,
            arrayOf(CommandClientHandler::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "writeStatus" -> {
                    val status = args?.firstOrNull() as? StatusMessage
                    if (status != null) {
                        synchronized(lock) {
                            trafficSnapshot = longArrayOf(
                                status.uplink,
                                status.downlink,
                                status.uplinkTotal,
                                status.downlinkTotal,
                                if (status.trafficAvailable) 1L else 0L
                            )
                        }
                    }
                    null
                }
                "connected", "disconnected", "setDefaultLogLevel", "clearLogs",
                "writeLogs", "writeGroups", "writeOutbounds", "initializeClashMode",
                "updateClashMode", "writeConnectionEvents" -> null
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxStatusHandler"
                else -> defaultValue(method.returnType)
            }
        } as CommandClientHandler
        val options = CommandClientOptions().apply {
            statusInterval = 1_000_000_000L
            addCommand(CommandStatus)
        }
        val client = newCommandClient(handler, options)
            ?: throw IllegalStateException("Unable to create sing-box status client")
        statusClient = client
        Thread({
            try {
                client.connect()
                Log.i(TAG, "SINGBOX_STATUS_CLIENT_CONNECTED")
            } catch (error: Throwable) {
                if (statusClient === client) statusClient = null
                Log.e(TAG, "SINGBOX_STATUS_CLIENT_CONNECT_FAILED", error)
            }
        }, "GoatVPN-SingBox-Status").start()
    }

    private fun stopRuntime(): Boolean = synchronized(lock) {
        val server = commandServer ?: return@synchronized true
        val client = statusClient
        statusClient = null
        if (client != null) {
            Thread({ runCatching { client.disconnect() } }, "GoatVPN-SingBox-StatusStop").start()
        }
        var serviceClosed = false
        var serverClosed = false
        try {
            server.closeService()
            serviceClosed = true
        } catch (error: Throwable) {
            Log.e(TAG, "SINGBOX_CLOSE_SERVICE_FAILED", error)
        }
        try {
            server.close()
            serverClosed = true
        } catch (error: Throwable) {
            Log.e(TAG, "SINGBOX_COMMAND_SERVER_CLOSE_FAILED", error)
        }
        if (serviceClosed && serverClosed) {
            commandServer = null
            trafficSnapshot = longArrayOf(0L, 0L, 0L, 0L, 0L)
            running = false
            Log.i(TAG, "SINGBOX_STOP_CONFIRMED")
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
                        ?: throw IllegalStateException("sing-box protect callback did not include a socket fd")
                    val socket = ParcelFileDescriptor.fromFd(fd)
                    val protected = try {
                        host.protectSocket(socket)
                    } finally {
                        runCatching { socket.close() }
                    }
                    if (!protected) throw IllegalStateException("VpnService.protect() rejected sing-box socket fd=" + fd)
                    null
                }
                "openTun" -> {
                    val options = args?.firstOrNull() as? TunOptions
                        ?: throw IllegalStateException("sing-box openTun callback omitted TunOptions")
                    check(!options.autoRoute) { "sing-box requested auto_route, but GoatVpnService owns Android routes" }
                    check(options.mtu == 1300) { "sing-box TUN MTU mismatch: " + options.mtu }
                    val tun = host.duplicateTunFd()
                        ?: throw IllegalStateException("GoatVpnService did not provide an established TUN")
                    try {
                        val fd = tun.detachFd()
                        Log.i(TAG, "SINGBOX_TUN_FD_RECEIVED fd=" + fd)
                        fd
                    } finally {
                        runCatching { tun.close() }
                    }
                }
                "getInterfaces" -> emptyNetworkInterfaceIterator()
                "startDefaultInterfaceMonitor", "closeDefaultInterfaceMonitor",
                "clearDNSCache", "registerMyInterface", "closeNeighborMonitor",
                "startNeighborMonitor", "sendNotification", "cancelNotification" -> null
                "underNetworkExtension", "underAppStore", "includeAllNetworks",
                "usePlatformShell", "usePlatformBridge", "useProcFS" -> false
                "readWIFIState" -> Libbox.newWIFIState("", "")
                "localDNSTransport" -> null
                "tailscaleHostname" -> "GoatVPN"
                "findConnectionOwner" -> throw UnsupportedOperationException("Connection owner lookup is not enabled")
                "checkPlatformShell", "openShellSession", "lookupUser",
                "lookupSFTPServer", "readSystemSSHHostKey", "createBridge" ->
                    throw UnsupportedOperationException("Unused platform callback: " + method.name)
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxPlatformInterface"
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
                "getSystemProxyStatus" -> SystemProxyStatus().apply {
                    available = false
                    enabled = false
                }
                "connectSSHAgent" -> -1
                "writeDebugMessage" -> {
                    val message = args?.firstOrNull()?.toString().orEmpty()
                    val safeMessage = redactNativeLog(message).take(2500)
                    Log.d(TAG, safeMessage)
                    runCatching { host.recordEngineLog("DEBUG", safeMessage) }
                    null
                }
                "serviceStop", "serviceReload", "setSystemProxyEnabled",
                "triggerNativeCrash" -> null
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxCommandHandler"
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
                "toString" -> "GoatVPNSingBoxEmptyInterfaceIterator"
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
                "toString" -> "GoatVPNSingBoxEmptyStringIterator"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            StringIterator::class.java.classLoader,
            arrayOf(StringIterator::class.java),
            handler
        ) as StringIterator
    }

    private fun redactNativeLog(input: String): String {
        return input
            .replace(Regex("(?i)(password|passwd|auth(?:_str)?|secret|uuid|token|authorization|private[_-]?key)(\\s*[=:]\\s*)[^\\s,;]+"), "$1$2[REDACTED]")
            .replace(Regex("(?i)(vless|vmess|trojan|ss|ssr|hysteria|hysteria2|tuic|anytls|shadowtls|masque|wireguard|wg|naive|socks5|socks4|socks|https?|ssh)://[^\\s]+"), "$1://[REDACTED]")
    }

    override fun onDestroy() {
        stopRuntime()
        super.onDestroy()
    }
}
