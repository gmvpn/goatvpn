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
 * IPC client for the isolated Xray process. Keeps the service bound between
 * start and stop so Android cannot destroy the native Core during measurements.
 */
internal class XrayProbeCore(private val context: Context) {
    private companion object { const val MSG_START = 1; const val MSG_STOP = 2; const val MSG_START_JSON = 3 }
    data class Session(val port: Int)

    private val lock = Any()
    @Volatile private var remote: Messenger? = null
    private var connection: ServiceConnection? = null
    private var isBound = false

    private fun ensureConnected() {
        synchronized(lock) {
            if (remote != null) return
            if (isBound) disconnect()
            val connected = CountDownLatch(1)
            val serviceConnection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: android.os.IBinder?) {
                    remote = binder?.let(::Messenger)
                    connected.countDown()
                }
                override fun onServiceDisconnected(name: ComponentName?) {
                    remote = null
                }
            }
            // Avoid loading XrayProbeService (and therefore any libXray class
            // references) in the libbox-owning Probe process.
            val intent = Intent().setClassName("com.goatvpn.app", "com.goatvpn.app.ProbeXrayService")
            val bound = try {
                context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
            } catch (error: SecurityException) {
                throw IllegalStateException(
                    "Xray fallback was denied by Android's signature-level BIND_PROBE_XRAY permission. Install GoatVPN and Probe from the paired APKs produced by the same Android Build run; separately signed APKs cannot bind this isolated helper.",
                    error
                )
            }
            if (!bound) throw IllegalStateException(
                "Unable to bind GoatVPN Xray helper. Verify GoatVPN is installed and both APKs came from the same paired Android Build artifact."
            )
            connection = serviceConnection
            isBound = true
            ProbeCrashLog.mark(context, "XRAY_IPC_BIND_WAIT timeoutMs=30000")
            if (!connected.await(30, TimeUnit.SECONDS) || remote == null) {
                disconnect()
                throw IllegalStateException("Timed out binding isolated Xray service")
            }
        }
    }

    private fun disconnect() {
        synchronized(lock) {
            val old = connection
            connection = null
            remote = null
            if (isBound && old != null) runCatching { context.unbindService(old) }
            isBound = false
        }
    }

    private fun request(what: Int, payload: Bundle = Bundle(), keepBound: Boolean): Bundle {
        ensureConnected()
        val replied = CountDownLatch(1)
        val response = AtomicReference<Bundle?>()
        val replyMessenger = Messenger(Handler(Looper.getMainLooper()) { message ->
            response.set(message.data)
            replied.countDown()
            true
        })
        try {
            val target = remote ?: throw IllegalStateException("Isolated Xray service disconnected")
            target.send(Message.obtain(null, what).apply {
                setData(payload)
                replyTo = replyMessenger
            })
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
            if (!keepBound) disconnect()
        }
    }

    fun start(shareLink: String, network: Network): Session {
        require(shareLink.isNotBlank()) { "Share link is empty" }
        val payload = Bundle().apply {
            putString("shareLink", shareLink)
            putParcelable("probeNetwork", network)
        }
        return try {
            val result = request(MSG_START, payload, keepBound = true)
            val port = result.getInt("port", -1)
            require(port in 1..65535) { "Isolated Xray returned an invalid SOCKS port" }
            Session(port)
        } catch (error: Exception) {
            disconnect()
            throw error
        }
    }

    fun startRawConfig(rawConfig: String, network: Network): Session {
        require(rawConfig.isNotBlank()) { "Xray JSON config is empty" }
        val payload = Bundle().apply {
            putString("xrayJson", rawConfig)
            putParcelable("probeNetwork", network)
        }
        return try {
            val result = request(MSG_START_JSON, payload, keepBound = true)
            val port = result.getInt("port", -1)
            require(port in 1..65535) { "Isolated Xray returned an invalid SOCKS port" }
            Session(port)
        } catch (error: Exception) {
            disconnect()
            throw error
        }
    }

    fun stop(): Boolean = try {
        val result = request(MSG_STOP, keepBound = false)
        val diagnostics = result.getString("diagnostics").orEmpty()
        if (diagnostics.isNotBlank()) {
            ProbeCrashLog.mark(context, "XRAY_NATIVE_DIAGNOSTICS " + diagnostics.take(6000))
        }
        result.getBoolean("stopped", false)
    } catch (error: Exception) {
        disconnect()
        throw error
    }
}
