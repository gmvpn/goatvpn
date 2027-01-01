package com.gmvpn.engine.hiddify

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddifySettingsPayloadTest {
    @Test
    fun vpnPayloadMatchesPinnedHiddifyAndroidDefaultsAndVpnMode() {
        val json = JSONObject(HiddifySettingsPayload.vpn(clashApiPort = 16756, debug = false))
        assertEquals("tcp://8.8.8.8", json.getString("remote-dns-address"))
        assertEquals("udp://1.1.1.1", json.getString("direct-dns-address"))
        assertFalse("VPN DNS must retain Core fallback instead of depending on one remote resolver", json.getBoolean("remote-dns-only"))
        assertEquals("ipv4_only", json.getString("ipv6-mode"))
        assertTrue(json.getBoolean("block-quic"))
        assertEquals("", json.getString("unowned-tun"))
        assertTrue(json.getBoolean("independent-dns-cache"))
        assertEquals(600, json.getInt("url-test-interval"))
        assertEquals("http://captive.apple.com/hotspot-detect.html", json.getString("connection-test-url"))
        assertTrue(json.getBoolean("enable-tun"))
        assertFalse(json.getBoolean("enable-mixed-port"))
        assertFalse(json.getBoolean("set-system-proxy"))
        assertEquals(16756, json.getInt("clash-api-port"))
        assertEquals("warn", json.getString("log-level"))
    }

    @Test
    fun vpnPayloadHonorsSystemProxyAndPhysicalBootstrapDns() {
        val json = JSONObject(HiddifySettingsPayload.vpn(
            clashApiPort = 16756,
            debug = false,
            systemProxyEnabled = true,
            directDnsAddress = "udp://192.0.2.53",
        ))
        assertTrue(json.getBoolean("set-system-proxy"))
        assertFalse(json.getBoolean("remote-dns-only"))
        assertEquals("udp://192.0.2.53", json.getString("direct-dns-address"))
    }

    @Test
    fun proxyPayloadUsesIsolatedMixedPortWithoutTun() {
        val json = JSONObject(HiddifySettingsPayload.proxy(mixedPort = 12334, clashApiPort = 16757, debug = true))
        assertFalse(json.getBoolean("enable-tun"))
        assertTrue(json.getBoolean("enable-mixed-port"))
        assertEquals(12334, json.getInt("mixed-port"))
        assertEquals(16757, json.getInt("clash-api-port"))
        assertEquals("debug", json.getString("log-level"))
        assertEquals("tcp://8.8.8.8", json.getString("remote-dns-address"))
    }
    @Test
    fun vpnPayloadAppliesEveryUserOwnedCoreOption() {
        val json = JSONObject(HiddifySettingsPayload.vpn(
            clashApiPort = 16756,
            debug = false,
            region = "ir",
            defaultProxy = "first",
            blockQuic = false,
            defaultOutbound = "direct",
            strictProxyFilter = true,
            networkBonding = true,
            independentDnsCache = false,
            resolveDestination = false,
            strictRoute = false,
            tunImplementation = "gvisor",
            mtu = 1400,
            routeExcludeAddress = listOf("10.0.0.0/8"),
            findProcess = true,
            logLevel = "info",
            enableTlsFragment = true,
            fragmentPackets = "sni",
            fragmentSize = "20-80",
            fragmentSleep = "10-30",
            fragmentMaxDelayMs = 120,
            mixedSniCase = true,
            spoofSni = "example.com",
            spoofMethod = "fake-ttl",
            spoofTtl = 3
        ))
        assertEquals("ir", json.getString("region"))
        assertEquals("first", json.getString("default-proxy"))
        assertFalse(json.getBoolean("block-quic"))
        assertEquals("direct", json.getString("default-outbound"))
        assertTrue(json.getBoolean("strict-proxy-filter"))
        assertTrue(json.getBoolean("network-bonding"))
        assertFalse(json.getBoolean("independent-dns-cache"))
        assertFalse(json.getBoolean("resolve-destination"))
        assertFalse(json.getBoolean("strict-route"))
        assertEquals("gvisor", json.getString("tun-implementation"))
        assertEquals(1400, json.getInt("mtu"))
        assertEquals("10.0.0.0/8", json.getJSONArray("route-exclude-address").getString(0))
        assertTrue(json.getBoolean("find-process"))
        assertEquals("info", json.getString("log-level"))
        val tls = json.getJSONObject("tls-tricks")
        assertTrue(tls.getBoolean("enable-fragment"))
        assertEquals("sni", tls.getString("fragment-packets"))
        assertEquals("20-80", tls.getString("fragment-size"))
        assertEquals("10-30", tls.getString("fragment-sleep"))
        assertEquals(120, tls.getInt("fragment-max-delay"))
        assertTrue(tls.getBoolean("mixed-sni-case"))
        assertEquals("example.com", tls.getString("spoof-sni"))
        assertEquals("fake-ttl", tls.getString("spoof-method"))
        assertEquals(3, tls.getInt("spoof-ttl"))
        assertFalse("Padding is intentionally disabled because the pinned Core does not apply it", tls.getBoolean("enable-padding"))
    }

}
