package com.goatvpn.app.engine.hiddify

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads the pinned Hiddify Core Clash-API traffic stream.
 * One monitor instance owns one WebSocket at a time and is intentionally
 * one-shot: the VPN service creates a fresh instance after each Core start.
 */
internal class GoatHiddifyTrafficMonitor(
    context: Context,
    private val onTraffic: (downloadBytes: Long, uploadBytes: Long) -> Unit
) {
    private val app = context.applicationContext
    private val running = AtomicBoolean(false)
    private val reconnectPending = AtomicBoolean(false)
    private val socketLock = Any()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "GoatVPN-Hiddify-Traffic").apply { isDaemon = true }
    }
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var retry: ScheduledFuture<*>? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        connect()
    }

    private fun connect() {
        if (!running.get()) return
        synchronized(socketLock) {
            if (!running.get() || socket != null) return
            val request = Request.Builder()
                .url("ws://127.0.0.1:16756/traffic")
                .build()
            try {
                socket = client.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        if (isCurrent(webSocket)) {
                            Log.i(TAG, "HIDDIFY_TRAFFIC_STREAM_OPEN code=${response.code}")
                        } else {
                            webSocket.close(1000, "Superseded traffic stream")
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (!running.get() || !isCurrent(webSocket)) return
                        try {
                            val json = JSONObject(text)
                            val down = json.optLong("down", 0L).coerceAtLeast(0L)
                            val up = json.optLong("up", 0L).coerceAtLeast(0L)
                            if (down > 0L || up > 0L) onTraffic(down, up)
                        } catch (error: Exception) {
                            Log.w(TAG, "HIDDIFY_TRAFFIC_MESSAGE_INVALID", error)
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        Log.w(TAG, "HIDDIFY_TRAFFIC_STREAM_FAILED http=${response?.code}", t)
                        onSocketTerminated(webSocket)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        Log.i(TAG, "HIDDIFY_TRAFFIC_STREAM_CLOSED code=$code reason=$reason")
                        onSocketTerminated(webSocket)
                    }
                })
            } catch (error: Exception) {
                Log.w(TAG, "HIDDIFY_TRAFFIC_STREAM_CONNECT_FAILED", error)
                scheduleReconnect()
            }
        }
    }

    private fun isCurrent(candidate: WebSocket): Boolean =
        synchronized(socketLock) { socket === candidate }

    private fun onSocketTerminated(ended: WebSocket) {
        synchronized(socketLock) {
            if (socket === ended) socket = null
        }
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (!running.get() || !reconnectPending.compareAndSet(false, true)) return
        try {
            val scheduled = scheduler.schedule({
                synchronized(socketLock) { retry = null }
                reconnectPending.set(false)
                connect()
            }, RECONNECT_DELAY_SECONDS, TimeUnit.SECONDS)
            synchronized(socketLock) {
                if (running.get()) {
                    retry = scheduled
                } else {
                    scheduled.cancel(false)
                    reconnectPending.set(false)
                }
            }
        } catch (error: Exception) {
            reconnectPending.set(false)
            if (running.get()) Log.w(TAG, "HIDDIFY_TRAFFIC_RECONNECT_SCHEDULE_FAILED", error)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val current = synchronized(socketLock) {
            retry?.cancel(false)
            retry = null
            reconnectPending.set(false)
            socket.also { socket = null }
        }
        current?.close(1000, "VPN core stopped")
        scheduler.shutdownNow()
        client.dispatcher.executorService.shutdownNow()
        client.connectionPool.evictAll()
    }

    companion object {
        private const val TAG = "GoatHiddifyTraffic"
        private const val RECONNECT_DELAY_SECONDS = 2L
    }
}
