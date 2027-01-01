package com.goatvpn.app.engine.hiddify

import android.content.Context
import android.util.Log
import android.os.Build
import com.goatvpn.app.data.ConfigEntity
import com.goatvpn.app.BuildConfig
import com.goatvpn.app.DiagnosticLogger
import com.gmvpn.engine.hiddify.HiddifyGrpcEndpoint
import com.gmvpn.engine.hiddify.HiddifySettingsPayload
import com.gmvpn.engine.hiddify.HiddifySystemInfoStream
import com.gmvpn.engine.hiddify.HiddifyCoreDownloadTestResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Service-facing owner for one Hiddify VPN session.
 *
 * The caller must choose this path before establishing the legacy TUN.
 * Hiddify creates its own TUN from PlatformInterface.openTun(); sharing the
 * legacy descriptor or starting both engines is explicitly rejected.
 *
 * GoatVpnService uses this session as the exclusive production engine owner.
 */
internal class GoatHiddifyEngineSession(
    context: Context,
    private val platform: GoatHiddifyPlatformInterface,
    private val legacyTunIsOpen: () -> Boolean,
    private val onCoreStopped: (messageType: Int, message: String) -> Unit = { _, _ -> },
) {
    private val appContext = context.applicationContext
    private val runtime = GoatHiddifyCoreRuntime(
        platform = platform,
        onCoreStopped = { type, message ->
            Log.w(TAG, "Core stopped asynchronously: type=$type")
            runCatching { onCoreStopped(type, message) }
                .onFailure { Log.e(TAG, "Core-stopped observer failed", it) }
        },
    )
    private val lifecycleMutex = Mutex()

    @Volatile
    private var selectedConfigId: String? = null
    private var activeGrpcListenAddress: String? = null

    @Volatile
    private var startCallReturned = false

    /**
     * Starts only when the legacy engine has not established a TUN.
     * The raw database profile is handed to Hiddify without legacy rendering.
     */
    suspend fun start(config: ConfigEntity) {
        lifecycleMutex.withLock {
            GoatHiddifyActivationGuard.requireNoLegacyTun(legacyTunIsOpen())
            check(selectedConfigId == null) {
                "Hiddify session already owns profile id=$selectedConfigId"
            }

            val profile = GoatHiddifyProfileInput.from(config)
            Log.i(TAG, "Hiddify session setup requested for profile id=${profile.configId}")

            try {
                val grpcPort = HiddifyGrpcEndpoint.reserveLoopbackPort()
                val setupOptions = GoatHiddifySetupOptions.create(
                    context = appContext,
                    mode = GoatHiddifySetupOptions.MODE_GRPC_BACKGROUND_INSECURE,
                    listen = HiddifyGrpcEndpoint.listenAddress(grpcPort),
                )
                val preferences = appContext.getSharedPreferences("goatvpn_settings", Context.MODE_PRIVATE)
                val systemProxyEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    preferences.getBoolean("system_proxy_enabled", false)
                val networkSettings = GoatHiddifyNetworkSettings.load(appContext)
                runtime.setup(
                    setupOptions,
                    HiddifySettingsPayload.vpn(
                        clashApiPort = 16756,
                        debug = BuildConfig.DEBUG,
                        systemProxyEnabled = systemProxyEnabled,
                        ipv6Mode = networkSettings.ipv6Mode,
                        remoteDnsAddress = networkSettings.remoteDnsAddress,
                        remoteDnsOnly = networkSettings.remoteDnsOnly,
                        remoteDnsDomainStrategy = networkSettings.remoteDnsDomainStrategy,
                        directDnsAddress = networkSettings.directDnsAddress,
                        directDnsDomainStrategy = networkSettings.directDnsDomainStrategy,
                        enableFakeDns = networkSettings.enableFakeDns,
                        region = networkSettings.region,
                        defaultProxy = networkSettings.defaultProxy,
                        blockQuic = networkSettings.blockQuic,
                        defaultOutbound = networkSettings.defaultOutbound,
                        unownedTun = networkSettings.unownedTun,
                        strictProxyFilter = networkSettings.strictProxyFilter,
                        networkBonding = networkSettings.networkBonding,
                        independentDnsCache = networkSettings.independentDnsCache,
                        resolveDestination = networkSettings.resolveDestination,
                        strictRoute = networkSettings.strictRoute,
                        tunImplementation = networkSettings.tunImplementation,
                        mtu = networkSettings.mtu,
                        autoRedirect = networkSettings.autoRedirect,
                        routeExcludeAddress = networkSettings.routeExcludeAddress,
                        findProcess = networkSettings.findProcess,
                        logLevel = networkSettings.logLevel,
                        enableTlsFragment = networkSettings.enableTlsFragment,
                        fragmentPackets = networkSettings.fragmentPackets,
                        fragmentSize = networkSettings.fragmentSize,
                        fragmentSleep = networkSettings.fragmentSleep,
                        fragmentMaxDelayMs = networkSettings.fragmentMaxDelayMs,
                        mixedSniCase = networkSettings.mixedSniCase,
                        spoofSni = networkSettings.spoofSni,
                        spoofMethod = networkSettings.spoofMethod,
                        spoofTtl = networkSettings.spoofTtl,
                        routeRuleJson = networkSettings.routeRuleJson,
                        chainStatus = networkSettings.chainStatus,
                        extraSecurityMode = networkSettings.extraSecurityMode,
                        extraSecurityWarpLicenseKey = networkSettings.extraSecurityWarpLicenseKey,
                        extraSecurityWarpMtu = networkSettings.extraSecurityWarpMtu,
                        extraSecurityPsiphonRegion = networkSettings.extraSecurityPsiphonRegion,
                        extraSecurityPsiphonProtocolMode = networkSettings.extraSecurityPsiphonProtocolMode,
                        extraSecurityPsiphonOslRootUrl = networkSettings.extraSecurityPsiphonOslRootUrl,
                        unblockerMode = networkSettings.unblockerMode,
                        unblockerWarpLicenseKey = networkSettings.unblockerWarpLicenseKey,
                        unblockerWarpEndpoint = networkSettings.unblockerWarpEndpoint,
                        unblockerWarpCleanIp = networkSettings.unblockerWarpCleanIp,
                        unblockerWarpCleanPort = networkSettings.unblockerWarpCleanPort,
                        unblockerWarpMtu = networkSettings.unblockerWarpMtu,
                        unblockerPsiphonRegion = networkSettings.unblockerPsiphonRegion,
                        unblockerPsiphonProtocolMode = networkSettings.unblockerPsiphonProtocolMode,
                        unblockerPsiphonConduitPairingId = networkSettings.unblockerPsiphonConduitPairingId,
                        unblockerPsiphonOslRootUrl = networkSettings.unblockerPsiphonOslRootUrl,
                        unblockerPsiphonBeastMode = networkSettings.unblockerPsiphonBeastMode,
                        psiphonKeepServer = networkSettings.psiphonKeepServer,
                    ),
                )
                runtime.start(profile)
                activeGrpcListenAddress = setupOptions.listen
                GoatHiddifyCoreRpcEndpointStore.write(appContext, setupOptions.listen, profile.configId)
                preferences.edit()
                    .putString("active_hiddify_grpc_listen", setupOptions.listen)
                    .putString("active_hiddify_core_config_id", profile.configId)
                    .apply()
                selectedConfigId = profile.configId
                // This records only the synchronous FFI return, not data-plane health.
                startCallReturned = true
                Log.i(TAG, "Hiddify start call returned for profile id=${profile.configId}")
            } catch (error: Throwable) {
                GoatHiddifyCoreRpcEndpointStore.clear(appContext)
                activeGrpcListenAddress = null
                appContext.getSharedPreferences("goatvpn_settings", Context.MODE_PRIVATE).edit()
                    .remove("active_hiddify_grpc_listen")
                    .remove("active_hiddify_core_config_id")
                    .apply()
                Log.e(TAG, "Hiddify session start failed; attempting serialized teardown", error)
                runCatching { runtime.stopAndClose() }
                    .onFailure { closeError ->
                        Log.e(TAG, "Hiddify failure teardown did not complete", closeError)
                    }
                throw error
            }
        }
    }

    /** Apply a profile in-place while preserving the current TUN whenever Core supports it. */
    suspend fun hotReload(config: ConfigEntity): Boolean = lifecycleMutex.withLock {
        check(selectedConfigId != null && startCallReturned) { "Hiddify session is not started" }
        val profile = GoatHiddifyProfileInput.from(config)
        val previousId = selectedConfigId
        DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_SESSION_HOT_RELOAD_REQUESTED",
            module = TAG, fields = mapOf("previousConfigId" to previousId, "candidateConfigId" to profile.configId))
        val reloaded = runtime.hotReload(profile)
        if (reloaded) {
            selectedConfigId = profile.configId
            appContext.getSharedPreferences("goatvpn_settings", Context.MODE_PRIVATE).edit()
                .putString("active_hiddify_core_config_id", profile.configId)
                .apply()
            activeGrpcListenAddress?.let { GoatHiddifyCoreRpcEndpointStore.write(appContext, it, profile.configId) }
            startCallReturned = true
            DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_SESSION_HOT_RELOAD_COMMITTED",
                module = TAG, fields = mapOf("previousConfigId" to previousId, "activeConfigId" to profile.configId))
        }
        reloaded
    }

    suspend fun verifyActiveOutbound(): Boolean = lifecycleMutex.withLock {
        selectedConfigId != null && startCallReturned && runtime.verifyActiveOutbound()
    }

    suspend fun testDownloadSpeed(sizeBytes: Long): HiddifyCoreDownloadTestResult = lifecycleMutex.withLock {
        check(selectedConfigId != null && startCallReturned) { "Hiddify session is not started" }
        runtime.testDownloadSpeed(sizeBytes)
    }

    suspend fun applyCurrentSettings() = lifecycleMutex.withLock {
        check(selectedConfigId != null && startCallReturned) { "Hiddify session is not started" }
        val preferences = appContext.getSharedPreferences("goatvpn_settings", Context.MODE_PRIVATE)
        val systemProxyEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            preferences.getBoolean("system_proxy_enabled", false)
        val networkSettings = GoatHiddifyNetworkSettings.load(appContext)
        runtime.applySettings(
            HiddifySettingsPayload.vpn(
                clashApiPort = 16756,
                debug = BuildConfig.DEBUG,
                systemProxyEnabled = systemProxyEnabled,
                ipv6Mode = networkSettings.ipv6Mode,
                remoteDnsAddress = networkSettings.remoteDnsAddress,
                remoteDnsOnly = networkSettings.remoteDnsOnly,
                remoteDnsDomainStrategy = networkSettings.remoteDnsDomainStrategy,
                directDnsAddress = networkSettings.directDnsAddress,
                directDnsDomainStrategy = networkSettings.directDnsDomainStrategy,
                enableFakeDns = networkSettings.enableFakeDns,
                region = networkSettings.region,
                defaultProxy = networkSettings.defaultProxy,
                blockQuic = networkSettings.blockQuic,
                defaultOutbound = networkSettings.defaultOutbound,
                        unownedTun = networkSettings.unownedTun,
                strictProxyFilter = networkSettings.strictProxyFilter,
                networkBonding = networkSettings.networkBonding,
                independentDnsCache = networkSettings.independentDnsCache,
                resolveDestination = networkSettings.resolveDestination,
                strictRoute = networkSettings.strictRoute,
                tunImplementation = networkSettings.tunImplementation,
                mtu = networkSettings.mtu,
                autoRedirect = networkSettings.autoRedirect,
                routeExcludeAddress = networkSettings.routeExcludeAddress,
                findProcess = networkSettings.findProcess,
                logLevel = networkSettings.logLevel,
                enableTlsFragment = networkSettings.enableTlsFragment,
                fragmentPackets = networkSettings.fragmentPackets,
                fragmentSize = networkSettings.fragmentSize,
                fragmentSleep = networkSettings.fragmentSleep,
                fragmentMaxDelayMs = networkSettings.fragmentMaxDelayMs,
                mixedSniCase = networkSettings.mixedSniCase,
                spoofSni = networkSettings.spoofSni,
                spoofMethod = networkSettings.spoofMethod,
                spoofTtl = networkSettings.spoofTtl,
                routeRuleJson = networkSettings.routeRuleJson,
                chainStatus = networkSettings.chainStatus,
                extraSecurityMode = networkSettings.extraSecurityMode,
                extraSecurityWarpLicenseKey = networkSettings.extraSecurityWarpLicenseKey,
                extraSecurityWarpMtu = networkSettings.extraSecurityWarpMtu,
                extraSecurityPsiphonRegion = networkSettings.extraSecurityPsiphonRegion,
                extraSecurityPsiphonProtocolMode = networkSettings.extraSecurityPsiphonProtocolMode,
                extraSecurityPsiphonOslRootUrl = networkSettings.extraSecurityPsiphonOslRootUrl,
                unblockerMode = networkSettings.unblockerMode,
                unblockerWarpLicenseKey = networkSettings.unblockerWarpLicenseKey,
                unblockerWarpEndpoint = networkSettings.unblockerWarpEndpoint,
                unblockerWarpCleanIp = networkSettings.unblockerWarpCleanIp,
                unblockerWarpCleanPort = networkSettings.unblockerWarpCleanPort,
                unblockerWarpMtu = networkSettings.unblockerWarpMtu,
                unblockerPsiphonRegion = networkSettings.unblockerPsiphonRegion,
                unblockerPsiphonProtocolMode = networkSettings.unblockerPsiphonProtocolMode,
                unblockerPsiphonConduitPairingId = networkSettings.unblockerPsiphonConduitPairingId,
                unblockerPsiphonOslRootUrl = networkSettings.unblockerPsiphonOslRootUrl,
                unblockerPsiphonBeastMode = networkSettings.unblockerPsiphonBeastMode,
                psiphonKeepServer = networkSettings.psiphonKeepServer,
            )
        )
    }

    /**
     * Stops Core before releasing the platform adapter's retained TUN FD.
     */
    suspend fun stopAndClose() {
        lifecycleMutex.withLock {
            // Runtime setup/start can fail before selectedConfigId is committed.
            // Always retry the runtime teardown barrier; the runtime itself
            // safely no-ops only when it is already NEW or CLOSED.
            runtime.stopAndClose()
            GoatHiddifyCoreRpcEndpointStore.clear(appContext)
            activeGrpcListenAddress = null
            appContext.getSharedPreferences("goatvpn_settings", Context.MODE_PRIVATE).edit()
                .remove("active_hiddify_grpc_listen")
                .remove("active_hiddify_core_config_id")
                .apply()
            selectedConfigId = null
            startCallReturned = false
        }
    }

    /** Read live traffic rates/totals from the active Core's official gRPC stream. */
    fun openSystemInfoStream(scope: CoroutineScope): HiddifySystemInfoStream {
        check(selectedConfigId != null && startCallReturned) {
            "Hiddify session is not started"
        }
        return runtime.openSystemInfoStream(scope)
    }

    fun currentProfileId(): String? = selectedConfigId

    fun didStartCallReturn(): Boolean = startCallReturned

    private companion object {
        const val TAG = "GoatHiddifySession"
    }
}

/** Pure ownership guard, kept separate so the TUN exclusion rule is unit-testable. */
internal object GoatHiddifyActivationGuard {
    fun requireNoLegacyTun(legacyTunOpen: Boolean) {
        check(!legacyTunOpen) {
            "Hiddify activation refused: legacy TUN is still established"
        }
    }
}
