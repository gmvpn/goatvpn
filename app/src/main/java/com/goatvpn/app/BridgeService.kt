package com.goatvpn.app

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.util.Log

class BridgeService : Service() {

    private val messenger by lazy {
        Messenger(BridgeHandler())
    }

    private inner class BridgeHandler :
        Handler(Looper.getMainLooper()) {

        override fun handleMessage(msg: Message) {

            if (msg.what != MSG_PROTECT_FD) {
                super.handleMessage(msg)
                return
            }

            val pfd = if (android.os.Build.VERSION.SDK_INT >= 33) {
                msg.data.getParcelable(
                    EXTRA_FD,
                    ParcelFileDescriptor::class.java
                )
            } else {
                @Suppress("DEPRECATION")
                msg.data.getParcelable<ParcelFileDescriptor>(
                    EXTRA_FD
                )
            }

            val result = try {
                if (pfd == null) {
                    false
                } else {
                    val fd = pfd.detachFd()

                    try {
                        GoatVpnService.protectSocket(fd)
                    } finally {
                        ParcelFileDescriptor.adoptFd(fd).close()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Protect request failed", e)
                false
            } finally {
                try {
                    pfd?.close()
                } catch (_: Exception) {
                }
            }

            val response = Message.obtain(
                null,
                MSG_PROTECT_RESULT
            ).apply {
                arg1 = msg.arg1
                arg2 = if (result) 1 else 0
            }

            try {
                msg.replyTo?.send(response)
            } catch (e: Exception) {
                Log.e(TAG, "Response delivery failed", e)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        return messenger.binder
    }

    companion object {
        private const val TAG = "BridgeService"

        const val MSG_PROTECT_FD = 100
        const val MSG_PROTECT_RESULT = 101
        const val EXTRA_FD = "protect_fd"
    }
}