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
 * The pinned DefaultHiddifyOptions enables the API on localhost:16756.
 */
internal class GoatHiddifyTrafficMonitor(
    context: Context,
    private val onTraffic: (downloadBytes: Long, uploadBytes: Long) -> Unit
) {
    private val app = context.applicationContext
    private val running = AtomicBoolean(false)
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
        val request = Request.Builder()
            .url("ws://127.0.0.1:16756/traffic")
            .build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "HIDDIFY_TRAFFIC_STREAM_OPEN code=${response.code}")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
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
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "HIDDIFY_TRAFFIC_STREAM_CLOSED code=$code reason=$reason")
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!running.get() || retry != null) return
        retry = try {
            scheduler.schedule({
                retry = null
                connect()
            }, 2, TimeUnit.SECONDS)
        } catch (_: Exception) {
            null
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        retry?.cancel(false)
        retry = null
        socket?.close(1000, "VPN core stopped")
        socket = null
        scheduler.shutdownNow()
        client.dispatcher.executorService.shutdownNow()
        client.connectionPool.evictAll()
    }

    companion object {
        private const val TAG = "GoatHiddifyTraffic"
    }
}
