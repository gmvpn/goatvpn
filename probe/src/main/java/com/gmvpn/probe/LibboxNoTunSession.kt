package com.gmvpn.probe

import android.content.Context
import android.util.Log
import dalvik.system.DexClassLoader
import java.io.File
import org.json.JSONObject
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isolated sing-box 1.14.9 session for Probe only.
 *
 * The generated config contains a local SOCKS inbound and explicitly has no
 * TUN inbound. The Android process must already be bound to the verified
 * cellular Network before this class is started.
 */
internal class LibboxNoTunSession private constructor(
    private val commandServer: Any,
    val socksPort: Int
) {
    companion object {
        private const val TAG = "GMVPNProbeLibbox"
        private const val LIBBOX_PACKAGE = "io.nekohasekai.libbox"
        private val setupDone = AtomicBoolean(false)
        private val setupLock = Any()
        @Volatile private var isolatedLoader: ClassLoader? = null

        private fun classLoader(context: Context): ClassLoader {
            isolatedLoader?.let { return it }
            synchronized(setupLock) {
                isolatedLoader?.let { return it }
                val runtimeJar = File(context.codeCacheDir, "libbox-runtime/classes.jar")
                if (!runtimeJar.isFile || runtimeJar.length() == 0L) {
                    runtimeJar.parentFile?.mkdirs()
                    context.assets.open("libbox/classes.jar").use { input ->
                        runtimeJar.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                val optimized = File(context.codeCacheDir, "libbox-dex").apply { mkdirs() }
                val loader = IsolatedLibboxClassLoader(
                    runtimeJar.absolutePath,
                    optimized.absolutePath,
                    context.applicationInfo.nativeLibraryDir,
                    context.classLoader
                )
                isolatedLoader = loader
                return loader
            }
        }

        /** Child-first only for gomobile/libbox packages; Android/JDK classes stay shared. */
        private class IsolatedLibboxClassLoader(
            dexPath: String,
            optimizedDirectory: String,
            librarySearchPath: String,
            parent: ClassLoader
        ) : DexClassLoader(dexPath, optimizedDirectory, librarySearchPath, parent) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                synchronized(getClassLoadingLock(name)) {
                    var loaded = findLoadedClass(name)
                    if (loaded == null && (name.startsWith("go.") ||
                            name.startsWith("io.nekohasekai.libbox."))) {
                        loaded = runCatching { findClass(name) }.getOrNull()
                    }
                    if (loaded == null) loaded = super.loadClass(name, false)
                    if (resolve) resolveClass(loaded)
                    return loaded
                }
            }
        }

        fun start(context: Context, descriptor: Map<String, Any?>, socksPort: Int): LibboxNoTunSession {
            require(socksPort in 1..65535)
            val config = JSONObject(com.gmvpn.engine.SingBoxRenderer.renderConfig(descriptor))
            config.getJSONArray("inbounds").getJSONObject(0).put("listen_port", socksPort)
            config.getJSONObject("route").put("auto_detect_interface", false)
            val configJson = config.toString()

            val loader = classLoader(context)
            val libbox = loader.loadClass("$LIBBOX_PACKAGE.Libbox")
            libbox.getMethod("touch").invoke(null)
            libbox.getMethod("checkConfig", String::class.java).invoke(null, configJson)
            val inbounds = config.getJSONArray("inbounds")
            check((0 until inbounds.length()).all {
                inbounds.getJSONObject(it).optString("type") != "tun"
            }) { "Probe sing-box config unexpectedly contains a TUN inbound" }
            val hasTun = libbox.getMethod("hasTunInbound", String::class.java)
                .invoke(null, configJson) as Boolean
            check(!hasTun) { "Pinned libbox reports a TUN inbound in Probe config" }

            synchronized(setupLock) {
                if (setupDone.compareAndSet(false, true)) {
                    try {
                        val optionsClass = loader.loadClass("$LIBBOX_PACKAGE.SetupOptions")
                        val options = optionsClass.getConstructor().newInstance()
                        optionsClass.getMethod("setBasePath", String::class.java)
                            .invoke(options, context.filesDir.absolutePath)
                        optionsClass.getMethod("setWorkingPath", String::class.java)
                            .invoke(options, context.filesDir.absolutePath)
                        optionsClass.getMethod("setTempPath", String::class.java)
                            .invoke(options, context.cacheDir.absolutePath)
                        optionsClass.getMethod("setFixAndroidStack", Boolean::class.javaPrimitiveType)
                            .invoke(options, true)
                        optionsClass.getMethod("setAppVersion", String::class.java)
                            .invoke(options, "GMVPN-Probe")
                        optionsClass.getMethod("setAppMarketingVersion", String::class.java)
                            .invoke(options, "0.1.0")
                        optionsClass.getMethod("setDebug", Boolean::class.javaPrimitiveType)
                            .invoke(options, false)
                        val port = ServerSocket(0).use { it.localPort }
                        optionsClass.getMethod("setCommandServerListenPort", Int::class.javaPrimitiveType)
                            .invoke(options, port)
                        optionsClass.getMethod("setCommandServerSecret", String::class.java)
                            .invoke(options, UUID.randomUUID().toString())
                        libbox.getMethod("setup", optionsClass).invoke(null, options)
                        Log.i(TAG, "LIBBOX_SETUP version=" + libbox.getMethod("version").invoke(null))
                    } catch (error: Throwable) {
                        setupDone.set(false)
                        throw IllegalStateException("Pinned libbox setup failed", error)
                    }
                }
            }

            val handlerClass = loader.loadClass("$LIBBOX_PACKAGE.CommandServerHandler")
            val platformClass = loader.loadClass("$LIBBOX_PACKAGE.PlatformInterface")
            val systemProxyStatus = runCatching {
                loader.loadClass("$LIBBOX_PACKAGE.SystemProxyStatus").getConstructor().newInstance()
            }.getOrNull()
            val handler = Proxy.newProxyInstance(
                handlerClass.classLoader, arrayOf(handlerClass),
                InvocationHandler { proxy, method, args ->
                    when (method.name) {
                        "serviceStop", "serviceReload", "setSystemProxyEnabled", "triggerNativeCrash" -> null
                        "writeDebugMessage" -> {
                            Log.d(TAG, "LIBBOX " + (args?.firstOrNull()?.toString() ?: ""))
                            null
                        }
                        "connectSSHAgent" -> 0
                        "getSystemProxyStatus" -> systemProxyStatus
                        "toString" -> "GMVPNProbeLibboxCommandHandler"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        else -> defaultValue(method.returnType)
                    }
                }
            )
            val platform = Proxy.newProxyInstance(
                platformClass.classLoader, arrayOf(platformClass),
                InvocationHandler { proxy, method, args ->
                    when (method.name) {
                        "openTun" -> throw IllegalStateException("TUN is forbidden in Probe no-TUN mode")
                        "autoDetectInterfaceControl" -> null
                        "includeAllNetworks", "underAppStore", "underNetworkExtension",
                        "usePlatformBridge", "usePlatformShell" -> false
                        "usePlatformAutoDetectInterfaceControl" -> true
                        "tailscaleHostname" -> ""
                        "registerMyInterface", "clearDNSCache", "startDefaultInterfaceMonitor",
                        "closeDefaultInterfaceMonitor", "startNeighborMonitor",
                        "closeNeighborMonitor", "cancelNotification", "sendNotification",
                        "checkPlatformShell" -> null
                        "toString" -> "GMVPNProbeLibboxPlatform"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        else -> defaultValue(method.returnType)
                    }
                }
            )

            val server = libbox.getMethod("newCommandServer", handlerClass, platformClass)
                .invoke(null, handler, platform)
            try {
                server.javaClass.getMethod("start").invoke(server)
                val overrideClass = loader.loadClass("$LIBBOX_PACKAGE.OverrideOptions")
                val overrides = overrideClass.getConstructor().newInstance()
                server.javaClass.getMethod(
                    "startOrReloadService", String::class.java, overrideClass
                ).invoke(server, configJson, overrides)
                Log.i(TAG, "LIBBOX_SERVICE_STARTED socksPort=$socksPort noTun=true")
                return LibboxNoTunSession(server, socksPort)
            } catch (error: Throwable) {
                runCatching { server.javaClass.getMethod("closeService").invoke(server) }
                runCatching { server.javaClass.getMethod("close").invoke(server) }
                throw IllegalStateException("Pinned libbox service failed to start", error)
            }
        }

        private fun defaultValue(type: Class<*>): Any? = when (type) {
            java.lang.Boolean.TYPE -> false
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Double.TYPE -> 0.0
            java.lang.Float.TYPE -> 0.0f
            java.lang.Short.TYPE -> 0.toShort()
            java.lang.Byte.TYPE -> 0.toByte()
            java.lang.Character.TYPE -> 0.toChar()
            java.lang.Void.TYPE -> null
            else -> null
        }
    }

    fun close(): Boolean {
        var closed = false
        try {
            commandServer.javaClass.getMethod("closeService").invoke(commandServer)
            closed = true
        } catch (error: Throwable) {
            Log.e(TAG, "LIBBOX_CLOSE_SERVICE_FAILED", error)
        } finally {
            runCatching { commandServer.javaClass.getMethod("close").invoke(commandServer) }
        }
        Log.i(TAG, "LIBBOX_SERVICE_CLOSED socksPort=$socksPort closed=$closed")
        return closed
    }
}
