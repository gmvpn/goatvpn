package com.gmvpn.probe

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * Restores the opt-in mobile Probe queue after a device reboot.
 *
 * Queue polling is restored only if the user previously enabled it and the
 * encrypted Issues-only GitHub credential is still available. The foreground
 * service then reacquires verified IranCell; it never falls back to Wi-Fi/VPN.
 */
class ProbeBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return

        val store = ProbeSecureStore(context)
        if (!store.isQueueEnabled() || !ProbeGitHubQueueClient(context).hasCredential()) {
            Log.i(TAG, "BOOT_QUEUE_NOT_RESTORED user opt-in or GitHub credential missing")
            return
        }

        val serviceIntent = Intent(context, ProbeForegroundService::class.java)
            .setAction(ProbeForegroundService.ACTION_QUEUE_START)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
            Log.i(TAG, "BOOT_QUEUE_RESTORE_REQUESTED")
        } catch (error: Exception) {
            // Android/OEM background-start restrictions can still block boot
            // restoration. Keep the opt-in flag so the next manual app launch
            // can restore the queue without asking for configuration again.
            Log.e(TAG, "BOOT_QUEUE_RESTORE_FAILED", error)
        }
    }

    companion object {
        private const val TAG = "GMVPNProbeBoot"
    }
}
