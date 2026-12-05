package com.gmvpn.probe

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var status: TextView
    private var receiverRegistered = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val ready = intent?.getBooleanExtra(
                ProbeForegroundService.EXTRA_READY, false
            ) ?: false
            val message = intent?.getStringExtra(
                ProbeForegroundService.EXTRA_MESSAGE
            ).orEmpty()
            status.text = if (ready) "READY — $message" else "NOT READY — $message"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 48, 40, 40)
        }
        val title = TextView(this).apply {
            text = "GMVPN Probe"
            textSize = 24f
        }
        status = TextView(this).apply {
            text = "Stopped. Start Probe to verify IranCell and bind this app process to its mobile network."
            textSize = 16f
            setPadding(0, 28, 0, 28)
        }
        val start = Button(this).apply {
            text = "Start Probe"
            setOnClickListener {
                if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.READ_PHONE_STATE), REQUEST_PHONE_STATE)
                    status.text = "Grant Phone permission, then press Start Probe again."
                    return@setOnClickListener
                }
                val intent = Intent(this@MainActivity, ProbeForegroundService::class.java)
                    .setAction(ProbeForegroundService.ACTION_START)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                status.text = "Starting cellular-only service…"
            }
        }
        val stop = Button(this).apply {
            text = "Stop Probe"
            setOnClickListener {
                stopService(Intent(this@MainActivity, ProbeForegroundService::class.java))
                status.text = "Stopped"
            }
        }
        val note = TextView(this).apply {
            text = "Foundation only: verifies IranCell (PLMN 43235), binds to cellular, and loads libXray. Config tests and GitHub job polling are not implemented yet."
            textSize = 13f
            setPadding(0, 24, 0, 0)
        }

        layout.addView(title)
        layout.addView(status)
        layout.addView(start)
        layout.addView(stop)
        layout.addView(note)
        setContentView(layout)
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(ProbeForegroundService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
        receiverRegistered = true
    }

    override fun onStop() {
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver)
            receiverRegistered = false
        }
        super.onStop()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS
            )
        }
    }

    companion object {
        private const val REQUEST_NOTIFICATIONS = 100
        private const val REQUEST_PHONE_STATE = 101
    }
}
