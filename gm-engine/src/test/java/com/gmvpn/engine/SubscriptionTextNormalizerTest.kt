package com.gmvpn.engine

import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionTextNormalizerTest {
    @Test
    fun decodesBase64LinkSubscriptions() {
        val plain = "tuic://11111111-1111-1111-1111-111111111111:secret@example.com:443\nanytls://secret@example.org:443"
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(plain.toByteArray())
        assertEquals(plain, SubscriptionTextNormalizer.decode(encoded))
    }


    @Test
    fun preservingDecoderKeepsDecodedUriTextExactly() {
        val plain = "shadowsocks://YWVzLTI1Ni1nY206cGFzcw==@example.com:8388#original\nvless://id@example.org:443?z=2&a=1#tag\n"
        val encoded = Base64.getEncoder().encodeToString(plain.toByteArray())
        assertEquals(plain, SubscriptionTextNormalizer.decodePreservingContent(encoded))
    }

    @Test
    fun preservingDecoderDoesNotTrimOrRewritePlainLinks() {
        val plain = "  shadowsocks://credential@example.com:8388?b=2&a=1#raw  "
        assertEquals(plain, SubscriptionTextNormalizer.decodePreservingContent(plain))
    }

    @Test
    fun normalizesShadowsocksSchemeAlias() {
        val normalized = SubscriptionTextNormalizer.decode(
            "shadowsocks://YWVzLTI1Ni1nY206cGFzcw==@example.com:8388"
        )
        assertTrue(normalized.startsWith("ss://"))
    }

    @Test
    fun combinesMultipleSingBoxOnlyLinksIntoSelectorConfig() {
        val plain = "tuic://11111111-1111-1111-1111-111111111111:secret@example.com:443\nanytls://secret@example.org:443"
        val configText = ExtendedSingBoxUriParser.parse(plain)!!
        val config = JSONObject(configText)
        val outbounds = config.getJSONArray("outbounds")
        assertEquals("selector", outbounds.getJSONObject(0).getString("type"))
        assertEquals(3, outbounds.length())
        assertTrue(outbounds.getJSONObject(0).getJSONArray("outbounds").length() == 2)
    }
}
