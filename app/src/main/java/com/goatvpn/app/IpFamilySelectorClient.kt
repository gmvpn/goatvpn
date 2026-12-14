package com.goatvpn.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.util.Log

/**
 * Main-process bridge to the isolated IP-family selector process.
 * Only the current Active identity and share link are sent; no test queue,
 * config-selection API, or Active-switch API is exposed to the selector.
 */
internal class IpFamilySelectorClient(context: Context) {
    private val appContext = context.applicationContext
    private val lock = Any()

    private data class DesiredActive(
        val configId: String,
        val shareLink: String,
        val generation: Long
    )

    @Volatile private var messenger: Messenger? = null
    @Volatile private var bound = false
    private var desired: DesiredActive? = null
    private var desiredGeneration = 0L
    private var lastSentGeneration = Long.MIN_VALUE

    private val connection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            synchronized(lock) {
                messenger = service?.let { Messenger(it) }
                lastSentGeneration = Long.MIN_VALUE
                sendDesiredLocked()
            }
            Log.i(TAG, "SELECTOR_SERVICE_CONNECTED")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            messenger = null
            lastSentGeneration = Long.MIN_VALUE
            Log.w(TAG, "SELECTOR_SERVICE_DISCONNECTED")
        }

        override fun onBindingDied(name: ComponentName?) {
            messenger = null
            synchronized(lock) {
                if (bound) {
                    runCatching { appContext.unbindService(connection) }
                    bound = false
                }
                bindLocked()
            }
        }

        override fun onNullBinding(name: ComponentName?) {
            messenger = null
            Log.e(TAG, "SELECTOR_SERVICE_NULL_BINDING")
        }
    }

    fun setActive(configId: String, shareLink: String, generation: Long) {
        if (configId.isBlank() || shareLink.isBlank()) return
        synchronized(lock) {
            if (generation < desiredGeneration) return
            desiredGeneration = generation
            desired = DesiredActive(configId, shareLink, generation)
            bindLocked()
            sendDesiredLocked()
        }
    }

    fun clear(generation: Long) {
        synchronized(lock) {
            if (generation < desiredGeneration) return
            desiredGeneration = generation
            desired = null
            sendDesiredLocked()
        }
    }

    private fun bindLocked() {
        if (bound || desired == null) return
        bound = runCatching {
            appContext.bindService(
                Intent(appContext, IpFamilySelectorService::class.java),
                connection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
            )
        }.getOrDefault(false)
        if (!bound) Log.e(TAG, "SELECTOR_BIND_FAILED")
    }

    private fun sendDesiredLocked() {
        val target = messenger ?: return
        if (lastSentGeneration == desiredGeneration) return

        val message = if (desired == null) {
            Message.obtain(null, IpFamilySelectorService.MSG_CLEAR_ACTIVE).apply {
                data = Bundle().apply {
                    putLong(IpFamilySelectorService.KEY_GENERATION, desiredGeneration)
                }
            }
        } else {
            val active = desired!!
            Message.obtain(null, IpFamilySelectorService.MSG_SET_ACTIVE).apply {
                data = Bundle().apply {
                    putString(IpFamilySelectorService.KEY_CONFIG_ID, active.configId)
                    putString(IpFamilySelectorService.KEY_CONFIG, active.shareLink)
                    putLong(IpFamilySelectorService.KEY_GENERATION, active.generation)
                }
            }
        }

        try {
            target.send(message)
            lastSentGeneration = desiredGeneration
        } catch (error: Exception) {
            messenger = null
            lastSentGeneration = Long.MIN_VALUE
            Log.e(TAG, "SELECTOR_MESSAGE_SEND_FAILED", error)
        }
    }

    fun shutdown() {
        synchronized(lock) {
            desired = null
            desiredGeneration++
            sendDesiredLocked()
            messenger = null
            if (bound) {
                runCatching { appContext.unbindService(connection) }
                bound = false
            }
        }
    }

    companion object {
        private const val TAG = "IpFamilySelectorClient"
    }
}
