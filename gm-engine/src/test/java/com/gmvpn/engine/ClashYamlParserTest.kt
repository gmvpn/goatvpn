package com.gmvpn.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ClashYamlParserTest {
    @Test
    fun parsesClashMetaTuicSubscription() {
        val raw = """
            proxies:
              - name: node-a
                type: tuic
                server: example.com
                port: 443
                uuid: 11111111-1111-1111-1111-111111111111
                password: secret
                congestion-controller: bbr
                udp-relay-mode: native
                sni: example.com
                alpn:
                  - h3
        """.trimIndent()
        val configText = ClashYamlParser.parse(raw)
        assertNotNull(configText)
        val config = JSONObject(configText!!)
        assertEquals("selector", config.getJSONArray("outbounds").getJSONObject(0).getString("type"))
        assertEquals("tuic", config.getJSONArray("outbounds").getJSONObject(1).getString("type"))
        assertEquals(NativeConfigClassifier.Kind.SING_BOX, NativeConfigClassifier.classify(configText)!!.kind)
    }

    @Test
    fun parsesNativeSingBoxYamlWithoutLossyClashMapping() {
        val raw = """
            outbounds:
              - type: anytls
                tag: node
                server: example.com
                server_port: 443
                password: secret
                tls:
                  enabled: true
                  server_name: example.com
        """.trimIndent()
        val configText = ClashYamlParser.parse(raw)
        assertNotNull(configText)
        assertEquals("anytls", JSONObject(configText!!).getJSONArray("outbounds").getJSONObject(0).getString("type"))
    }

    @Test
    fun parsesClashWireGuardAsEndpoint() {
        val raw = """
            proxies:
              - name: wg
                type: wireguard
                server: 198.51.100.1
                port: 51820
                private-key: privateKey
                public-key: publicKey
                ip: 10.0.0.2/32
        """.trimIndent()
        val configText = ClashYamlParser.parse(raw)
        assertNotNull(configText)
        val config = JSONObject(configText!!)
        assertEquals("wireguard", config.getJSONArray("endpoints").getJSONObject(0).getString("type"))
        assertEquals(NativeConfigClassifier.Kind.SING_BOX, NativeConfigClassifier.classify(configText)!!.kind)
    }

    @Test
    fun acceptsFullXrayYamlConfig() {
        val raw = """
            outbounds:
              - protocol: vless
                tag: proxy
                settings:
                  vnext: []
        """.trimIndent()
        val configText = ClashYamlParser.parse(raw)
        assertNotNull(configText)
        assertEquals(NativeConfigClassifier.Kind.XRAY, NativeConfigClassifier.classify(configText!!)!!.kind)
    }

    @Test
    fun acceptsStandaloneXrayOutboundYaml() {
        val raw = """
            protocol: vless
            tag: proxy
            settings:
              vnext: []
        """.trimIndent()
        val configText = ClashYamlParser.parse(raw)
        assertNotNull(configText)
        assertEquals(NativeConfigClassifier.Kind.XRAY, NativeConfigClassifier.classify(configText!!)!!.kind)
    }

    @Test
    fun convertsNestedSelectorGroupsAndCommonClashRules() {
        val raw = """
            proxies:
              - name: node
                type: socks5
                server: example.com
                port: 1080
            proxy-groups:
              - name: base
                type: select
                proxies: [node]
              - name: GLOBAL
                type: select
                proxies: [base, DIRECT]
            rules:
              - DOMAIN-SUFFIX,example.com,base
              - IP-CIDR,192.0.2.0/24,DIRECT,no-resolve
              - MATCH,GLOBAL
        """.trimIndent()
        val config = JSONObject(requireNotNull(ClashYamlParser.parse(raw)))
        val outbounds = config.getJSONArray("outbounds")
        val selectors = (0 until outbounds.length())
            .map { outbounds.getJSONObject(it) }
            .filter { it.optString("type") == "selector" }
        assertEquals(2, selectors.size)
        assertEquals("clash-0", selectors[0].getJSONArray("outbounds").getString(0))
        assertEquals("gm-probe-clash-group-0", selectors[1].getJSONArray("outbounds").getString(0))
        assertEquals("clash-direct", selectors[1].getJSONArray("outbounds").getString(1))
        assertEquals("gm-probe-clash-group-1", config.getJSONObject("route").getString("final"))
        val rules = config.getJSONObject("route").getJSONArray("rules")
        assertEquals(2, rules.length())
        assertEquals("example.com", rules.getJSONObject(0).getJSONArray("domain_suffix").getString(0))
        assertEquals("192.0.2.0/24", rules.getJSONObject(1).getJSONArray("ip_cidr").getString(0))
        assertEquals(NativeConfigClassifier.Kind.SING_BOX, NativeConfigClassifier.classify(config.toString())!!.kind)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCyclicClashSelectorGroups() {
        ClashYamlParser.parse(
            """
                proxies:
                  - name: node
                    type: socks5
                    server: example.com
                    port: 1080
                proxy-groups:
                  - name: first
                    type: select
                    proxies: [second]
                  - name: second
                    type: select
                    proxies: [first]
            """.trimIndent()
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsAmbiguousIndependentClashSelectorRoots() {
        ClashYamlParser.parse(
            """
                proxies:
                  - name: node
                    type: socks5
                    server: example.com
                    port: 1080
                proxy-groups:
                  - name: first
                    type: select
                    proxies: [node]
                  - name: second
                    type: select
                    proxies: [node]
            """.trimIndent()
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsClashRejectDropUntilDropSemanticsAreMapped() {
        ClashYamlParser.parse(
            """
                proxies:
                  - name: node
                    type: socks5
                    server: example.com
                    port: 1080
                rules:
                  - MATCH,REJECT-DROP
            """.trimIndent()
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnmappedClashRuleTypesRatherThanDroppingThem() {
        ClashYamlParser.parse(
            """
                proxies:
                  - name: node
                    type: socks5
                    server: example.com
                    port: 1080
                rules:
                  - GEOIP,CN,DIRECT
            """.trimIndent()
        )
    }

    @Test
    fun rejectsEveryUnmappedClashPolicySectionInsteadOfDroppingIt() {
        val base = """
            proxies:
              - name: node
                type: socks5
                server: example.com
                port: 1080
        """.trimIndent()
        val sections = listOf(
            "dns:\n  enable: true",
            "tun:\n  enable: true",
            "listeners:\n  - name: inbound",
            "rule-providers:\n  ads: {}",
            "proxy-providers:\n  nodes: {}",
            "script:\n  shortcuts: {}",
            "sub-rules:\n  ads: []"
        )
        sections.forEach { section ->
            try {
                ClashYamlParser.parse(base + "\n" + section)
                throw AssertionError("Expected explicit rejection for " + section.substringBefore(':'))
            } catch (expected: IllegalArgumentException) {
                // Expected: the current adapter must not silently drop policy.
            }
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedProxyGroupTypes() {
        ClashYamlParser.parse(
            """
                proxies:
                  - name: node
                    type: tuic
                    server: example.com
                    port: 443
                    uuid: 11111111-1111-1111-1111-111111111111
                    password: secret
                proxy-groups:
                  - name: AUTO
                    type: url-test
                    proxies:
                      - node
            """.trimIndent()
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnknownProxyGroupMembers() {
        ClashYamlParser.parse(
            """
                proxies:
                  - name: node
                    type: tuic
                    server: example.com
                    port: 443
                    uuid: 11111111-1111-1111-1111-111111111111
                    password: secret
                proxy-groups:
                  - name: SELECT
                    type: select
                    proxies:
                      - node
                      - missing-node
            """.trimIndent()
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnknownClashProxyTypes() {
        ClashYamlParser.parse(
            """
                proxies:
                  - name: unsupported
                    type: custom-unknown
                    server: example.com
                    port: 443
            """.trimIndent()
        )
    }
}
