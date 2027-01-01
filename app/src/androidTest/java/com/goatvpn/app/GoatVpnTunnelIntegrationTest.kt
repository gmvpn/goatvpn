package com.goatvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device integration checks. Connect GoatVPN manually before running the TUN
 * test; this deliberately validates the real Android VPN/Core path, not a mock.
 */
@RunWith(AndroidJUnit4::class)
class GoatVpnTunnelIntegrationTest {
    @Test
    fun connectedVpnHasAnEstablishedTunAndFreshCoreOutboundVerification() = runBlocking {
        assumeTrue("Connect GoatVPN before running this device test",
            GoatVpnService.hasEstablishedHiddifyTunForDiagnostics())
        assertTrue("Hiddify must retain a live Android TUN descriptor",
            GoatVpnService.hasEstablishedHiddifyTunForDiagnostics())
        assertTrue("Hiddify UrlTestActive must return a fresh successful result",
            GoatVpnService.verifyActiveTunnelForDiagnostics())
    }

    @Test
    fun deviceExposesAUsablePhysicalNetworkForCoreBindingAndDns() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val usable = manager.allNetworks.any { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@any false
            val links = manager.getLinkProperties(network) ?: return@any false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                !links.interfaceName.isNullOrBlank() &&
                links.dnsServers.isNotEmpty()
        }
        assertTrue("A non-VPN physical network with interface and DNS must be available", usable)
    }
}
