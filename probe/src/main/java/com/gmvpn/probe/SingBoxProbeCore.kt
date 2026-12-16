package com.gmvpn.probe

import android.content.Context
import android.os.Build
import android.util.Log
import com.gmvpn.engine.SingBoxRenderer
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.WIFIState
import io.nekohasekai.libbox.goClose
import io.nekohasekai.libbox.newCommandServer
import io.nekohasekai.libbox.setup
import org.json.JSONObject
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.io.File

/**
 * Real sing-box 1.14.9 runtime for Probe's local SOCKS-only measurements.
 *
 * The Android process is already bound to the verified cellular Network by
 * CellularNetworkController. This runtime deliberately has no TUN inbound.
 */
internal class SingBoxProbeCore(context: Context) {
    private val app = context.applicationContext

    data class Session internal constructor(
        val port: Int,
        internal val commandServer: CommandServer
    )

    companion object {
        private const val TAG = "GMVPNProbeSingBox"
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

    private fun ensureSetup() {
        if (setupComplete) return
        synchronized(setupLock) {
            if (setupComplete) return
            val base = File(app.filesDir, "singbox").apply { mkdirs() }
            val work = File(app.filesDir, "singbox-work").apply { mkdirs() }
            val temp = File(app.cacheDir, "singbox").apply { mkdirs() }
            setup(
                SetupOptions(
                    basePath = base.absolutePath,
                    workingPath = work.absolutePath,
                    tempPath = temp.absolutePath,
                    fixAndroidStack = false,
                    commandServerListenPort = 0,
                    commandServerSecret = "",
                    logMaxLines = 500,
                    debug = false,
                    crashReportSource = "GMVPN-Probe",
                    appVersion = "0.1.0",
                    appMarketingVersion = "0.1.0",
                    oomKillerEnabled = false,
                    oomKillerDisabled = true,
                    oomMemoryLimit = 0L,
                    powerReportEnabled = false,
                    platformMetadata = JSONObject().apply {
                        put("os", "Android " + Build.VERSION.RELEASE)
                        put("sdk", Build.VERSION.SDK_INT)
                        put("device", Build.MANUFACTURER + "/" + Build.MODEL)
                    }.toString()
                )
            )
            setupComplete = true
            Log.i(TAG, "LIBBOX_SETUP_OK engine=$ENGINE_VERSION")
        }
    }

    private fun platformInterface(): PlatformInterface {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "usePlatformAutoDetectInterfaceControl" -> true
                // The whole Probe process is already bound to the validated
                // cellular Network; do not rebind native sockets to another net.
                "autoDetectInterfaceControl", "clearDNSCache", "registerMyInterface",
                "startDefaultInterfaceMonitor", "closeDefaultInterfaceMonitor",
                "startNeighborMonitor", "closeNeighborMonitor",
                "sendNotification", "cancelNotification" -> null
                "openTun" -> throw UnsupportedOperationException("Probe sing-box runtime does not use TUN")
                "findConnectionOwner" -> throw UnsupportedOperationException("Connection owner lookup is not used by Probe")
                "getInterfaces" -> emptyList<Any>()
                "underNetworkExtension", "underAppStore", "includeAllNetworks",
                "usePlatformShell", "usePlatformBridge" -> false
                "readWIFIState" -> WIFIState("", "")
                "localDNSTransport" -> null
                "tailscaleHostname" -> "GMVPN-Probe"
                "checkPlatformShell", "openShellSession", "lookupUser",
                "lookupSFTPServer", "readSystemSSHHostKey", "createBridge" ->
                    throw UnsupportedOperationException("Platform operation is not used by Probe: ${method.name}")
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GMVPNProbePlatformInterface"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            PlatformInterface::class.java.classLoader,
            arrayOf(PlatformInterface::class.java),
            handler
        ) as PlatformInterface
    }

    private fun commandHandler(): CommandServerHandler {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "getSystemProxyStatus" -> SystemProxyStatus(false, false)
                "connectSSHAgent" -> -1
                "writeDebugMessage" -> {
                    Log.d(TAG, args?.firstOrNull()?.toString().orEmpty())
                    null
                }
                "serviceStop", "serviceReload", "setSystemProxyEnabled",
                "triggerNativeCrash" -> null
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GMVPNProbeCommandHandler"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            CommandServerHandler::class.java.classLoader,
            arrayOf(CommandServerHandler::class.java),
            handler
        ) as CommandServerHandler
    }

    fun start(descriptor: Map<String, Any?>): Session {
        ensureSetup()
        val port = ServerSocket(0).use { it.localPort }
        val server = checkNotNull(newCommandServer(commandHandler(), platformInterface()))
        try {
            server.start()
            val config = SingBoxRenderer.renderConfig(descriptor, port)
            val configJson = JSONObject(config).toString()
            server.startOrReloadService(
                configJson,
                OverrideOptions(false, emptyList(), emptyList())
            )
            Log.i(TAG, "SINGBOX_START_REQUEST engine=$ENGINE_VERSION port=$port protocol=${descriptor["protocol"]}")
            return Session(port, server)
        } catch (error: Exception) {
            runCatching { server.closeService() }
            runCatching { server.use { it.goClose() } }
            throw error
        }
    }

    fun stop(session: Session): Boolean {
        return try {
            session.commandServer.closeService()
            session.commandServer.use { it.goClose() }
            Log.i(TAG, "SINGBOX_STOP_REQUEST port=${session.port}")
            true
        } catch (error: Exception) {
            Log.e(TAG, "SINGBOX_STOP_FAILED type=${error.javaClass.simpleName}")
            false
        }
    }
}
