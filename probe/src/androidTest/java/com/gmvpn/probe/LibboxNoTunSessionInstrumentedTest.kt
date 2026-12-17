package com.gmvpn.probe

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.net.Socket

@RunWith(AndroidJUnit4::class)
class LibboxNoTunSessionInstrumentedTest {
    @Test
    fun startsLocalSocksWithoutTunAndStopsCleanly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val descriptor = mapOf<String, Any?>(
            "schemaVersion" to 1,
            "protocol" to "hysteria2",
            "server" to "127.0.0.1",
            "port" to 443,
            "auth" to "synthetic-test-secret",
            "security" to "tls",
            "sni" to "example.invalid"
        )
        val port = 20841
        val session = LibboxNoTunSession.start(context, descriptor, port)
        try {
            assertTrue("libbox must expose the local SOCKS5 listener", socksHandshake(port))
        } finally {
            assertTrue("libbox closeService must succeed", session.close())
        }
        assertFalse("SOCKS listener must be gone after shutdown", canConnect(port))
    }

    private fun socksHandshake(port: Int): Boolean {
        return Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            socket.soTimeout = 2_000
            socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
            socket.getOutputStream().flush()
            val version = socket.getInputStream().read()
            val method = socket.getInputStream().read()
            assertEquals(0x05, version)
            assertEquals(0x00, method)
            true
        }
    }

    private fun canConnect(port: Int): Boolean {
        return runCatching {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300) }
        }.isSuccess
    }
}
