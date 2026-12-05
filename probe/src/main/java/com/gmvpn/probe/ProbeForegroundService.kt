package com.gmvpn.probe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import libXray.LibXray

class ProbeForegroundService : Service() {
    private var networkController: CellularNetworkController? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Waiting for IranCell mobile network"))
        networkController = CellularNetworkController(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val controller = networkController ?: CellularNetworkController(this).also {
            networkController = it
        }
        controller.requestCellular { ready, message ->
            if (ready) {
                runCatching {
                    // Confirms that the pinned libXray AAR loads in this process.
                    LibXray.touch()
                }.onFailure { error ->
                    Log.e(TAG, "LIBXRAY_LOAD_FAILED", error)
                    broadcastStatus(false, "libXray load failed: ${error.javaClass.simpleName}")
                    updateNotification("Xray core unavailable")
                    return@requestCellular
                }
            }
            broadcastStatus(ready, message)
            updateNotification(message)
        }

        return START_STICKY
    }

    override fun onDestroy() {
        networkController?.stop()
        networkController = null
        broadcastStatus(false, "Probe service stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "GMVPN Probe",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent status for cellular network testing"
            }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("GMVPN Probe active")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun broadcastStatus(ready: Boolean, message: String) {
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_READY, ready)
                .putExtra(EXTRA_MESSAGE, message)
        )
    }

    companion object {
        const val ACTION_START = "com.gmvpn.probe.START"
        const val ACTION_STOP = "com.gmvpn.probe.STOP"
        const val ACTION_STATUS = "com.gmvpn.probe.STATUS"
        const val EXTRA_READY = "ready"
        const val EXTRA_MESSAGE = "message"
        private const val CHANNEL_ID = "gmvpn_probe_service"
        private const val NOTIFICATION_ID = 2101
        private const val TAG = "GMVPNProbeService"
    }
}
