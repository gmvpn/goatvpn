package com.gmvpn.probe

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * IPC client for the isolated Xray process. libXray and libbox must never be
 * loaded into the same process because each embeds an independent Go runtime.
 */
internal class XrayProbeCore(private val context: Context) {
    data class Session(val port: Int)

    private fun request(what: Int, payload: Bundle = Bundle()): Bundle {
        val connected = CountDownLatch(1)
        val replied = CountDownLatch(1)
        val remote = AtomicReference<Messenger?>()
        val response = AtomicReference<Bundle?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: android.os.IBinder?) {
                remote.set(Messenger(binder))
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                remote.set(null)
                connected.countDown()
            }
        }
        val replyMessenger = Messenger(Handler(Looper.getMainLooper()) { message ->
            response.set(message.data)
            replied.countDown()
            true
        })
        val intent = Intent(context, XrayProbeService::class.java)
        val bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        if (!bound) throw IllegalStateException("Unable to bind isolated Xray service")
        try {
            if (!connected.await(10, TimeUnit.SECONDS)) {
                throw IllegalStateException("Timed out binding isolated Xray service")
            }
            val target = remote.get() ?: throw IllegalStateException("Isolated Xray service disconnected")
            val message = Message.obtain(null, what).apply {
                data = payload
                replyTo = replyMessenger
            }
            target.send(message)
            if (!replied.await(35, TimeUnit.SECONDS)) {
                throw IllegalStateException("Timed out waiting for isolated Xray engine response")
            }
            val result = response.get() ?: throw IllegalStateException("Isolated Xray service returned no response")
            if (!result.getBoolean("success", false)) {
                throw IllegalStateException(result.getString("error") ?: "Isolated Xray operation failed")
            }
            return result
        } catch (error: RemoteException) {
            throw IllegalStateException("Isolated Xray IPC failed", error)
        } finally {
            runCatching { context.unbindService(connection) }
        }
    }

    fun start(shareLink: String, network: Network): Session {
        require(shareLink.isNotBlank()) { "Share link is empty" }
        val payload = Bundle().apply {
            putString("shareLink", shareLink)
            putParcelable("cellularNetwork", network)
        }
        val result = request(XrayProbeService.MSG_START, payload)
        val port = result.getInt("port", -1)
        require(port in 1..65535) { "Isolated Xray returned an invalid SOCKS port" }
        return Session(port)
    }

    fun stop(): Boolean = request(XrayProbeService.MSG_STOP).getBoolean("stopped", false)
}
