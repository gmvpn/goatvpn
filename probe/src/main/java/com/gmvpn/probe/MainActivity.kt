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
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var queueStatus: TextView
    private lateinit var configInput: EditText
    private lateinit var tokenInput: EditText
    private var receiverRegistered = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val queueRefresh = object : Runnable {
        override fun run() {
            refreshQueueStatus()
            mainHandler.postDelayed(this, 30_000L)
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val ready = intent?.getBooleanExtra(
                ProbeForegroundService.EXTRA_READY, false
            ) ?: false
            val message = intent?.getStringExtra(
                ProbeForegroundService.EXTRA_MESSAGE
            ).orEmpty()
            val statusIntent = intent
            if (statusIntent != null &&
                statusIntent.hasExtra(ProbeForegroundService.EXTRA_QUEUE_QUEUED)
            ) {
                val queued = statusIntent.getIntExtra(ProbeForegroundService.EXTRA_QUEUE_QUEUED, 0)
                val claimed = statusIntent.getIntExtra(ProbeForegroundService.EXTRA_QUEUE_CLAIMED, 0)
                val updatedAt = statusIntent.getLongExtra(ProbeForegroundService.EXTRA_QUEUE_UPDATED_AT, 0L)
                val updatedText = if (updatedAt > 0L) {
                    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                        .format(Date(updatedAt))
                } else {
                    "—"
                }
                queueStatus.text = "GITHUB PROBE QUEUE\nWaiting: $queued\nIn progress: $claimed\nActive total: ${queued + claimed}\nUpdated: $updatedText"
            }
            val resultJson = intent?.getStringExtra(
                ProbeForegroundService.EXTRA_RESULT
            )
            if (intent?.hasExtra(ProbeForegroundService.EXTRA_MESSAGE) == true ||
                !resultJson.isNullOrBlank()
            ) {
                status.text = if (resultJson.isNullOrBlank()) {
                    if (ready) "READY — $message" else "NOT READY — $message"
                } else {
                    renderResult(resultJson)
                }
            }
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
            text = "GMVPN Probe — Xray 26.10.31"
            textSize = 23f
        }
        status = TextView(this).apply {
            text = "Stopped. Start Probe to verify IranCell and bind this app process to its mobile network."
            textSize = 15f
            setPadding(0, 20, 0, 20)
        }
        queueStatus = TextView(this).apply {
            text = "GITHUB PROBE QUEUE\nWaiting: —\nIn progress: —\nActive total: —\nUpdated: —"
            textSize = 15f
            setPadding(18, 14, 18, 14)
        }
        configInput = EditText(this).apply {
            hint = "Paste a VLESS / VMess / Trojan / Shadowsocks share link"
            minLines = 3
            maxLines = 5
            gravity = android.view.Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setPadding(18, 14, 18, 14)
        }

        tokenInput = EditText(this).apply {
            hint = "Fine-grained GitHub token (Issues: Read and write only)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setPadding(18, 14, 18, 14)
        }
        val saveToken = Button(this).apply {
            text = "Save encrypted GitHub Probe token"
            setOnClickListener {
                val token = tokenInput.text?.toString()?.trim().orEmpty()
                if (token.isBlank()) {
                    status.text = "Enter the limited Issues-only token first."
                } else {
                    runCatching { ProbeSecureStore(this@MainActivity).saveToken(token) }
                        .onSuccess {
                            tokenInput.text?.clear()
                            status.text = "Probe token encrypted and saved in Android Keystore."
                        }
                        .onFailure {
                            status.text = "Could not save Probe token: ${it.message}"
                        }
                }
            }
        }
        val start = Button(this).apply {
            text = "Start Probe — IranCell only"
            setOnClickListener { startProbeService(ProbeForegroundService.ACTION_START) }
        }
        val queue = Button(this).apply {
            text = "Connect to GitHub job queue"
            setOnClickListener {
                if (!ProbeGitHubQueueClient(this@MainActivity).hasCredential()) {
                    status.text = "Save the limited GitHub Probe token before connecting."
                } else {
                    startProbeService(ProbeForegroundService.ACTION_QUEUE_START)
                }
            }
        }
        val health = Button(this).apply {
            text = "Run Health Test (16 KiB)"
            setOnClickListener { startTest(ProbeForegroundService.ACTION_TEST_HEALTH) }
        }
        val speed = Button(this).apply {
            text = "Run Speed Test (512 KiB)"
            setOnClickListener { startTest(ProbeForegroundService.ACTION_TEST_SPEED) }
        }
        val stop = Button(this).apply {
            text = "Stop Probe"
            setOnClickListener {
                startProbeService(ProbeForegroundService.ACTION_STOP)
                stopService(Intent(this@MainActivity, ProbeForegroundService::class.java))
                status.text = "Stopped"
            }
        }
        val note = TextView(this).apply {
            text = "Tests run through the pinned libXray core over the verified IranCell mobile network. Wi-Fi and the personal VPN are not used as fallback. If cellular binding is lost, the result is INCONCLUSIVE."
            textSize = 12f
            setPadding(0, 16, 0, 0)
        }

        layout.addView(title)
        layout.addView(status)
        layout.addView(queueStatus)
        layout.addView(tokenInput)
        layout.addView(saveToken)
        layout.addView(configInput)
        layout.addView(start)
        layout.addView(queue)
        layout.addView(health)
        layout.addView(speed)
        layout.addView(stop)
        layout.addView(note)
        setContentView(layout)
    }

    private fun startTest(action: String) {
        val shareLink = configInput.text?.toString()?.trim().orEmpty()
        if (shareLink.isBlank()) {
            status.text = "Paste a proxy share link first."
            return
        }
        startProbeService(action, shareLink)
    }

    private fun startProbeService(action: String, shareLink: String? = null) {
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.READ_PHONE_STATE),
                REQUEST_PHONE_STATE
            )
            status.text = "Grant Phone permission, then press the action again."
            return
        }
        val intent = Intent(this, ProbeForegroundService::class.java)
            .setAction(action)
        if (shareLink != null) {
            intent.putExtra(ProbeForegroundService.EXTRA_CONFIG, shareLink)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        status.text = when (action) {
            ProbeForegroundService.ACTION_TEST_HEALTH -> "Starting Xray Health test over IranCell…"
            ProbeForegroundService.ACTION_TEST_SPEED -> "Starting Xray Speed test over IranCell…"
            ProbeForegroundService.ACTION_QUEUE_START -> "Connecting to GitHub Probe queue over IranCell…"
            ProbeForegroundService.ACTION_STOP -> "Stopping Probe…"
            else -> "Starting cellular-only Probe service…"
        }
    }

    private fun renderResult(raw: String): String {
        return runCatching {
            val json = JSONObject(raw)
            buildString {
                append("TEST: ").append(json.optString("type")).append('\n')
                append("STATUS: ").append(json.optString("status")).append('\n')
                append("Target: ").append(json.optString("selectedTarget", "—")).append('\n')
                append("Proxy speed: ").append(json.opt("speedKbps")).append(" KB/s\n")
                append("Direct speed: ").append(json.opt("directSpeedKbps")).append(" KB/s\n")
                append("Cloudflare: ").append(json.opt("target1SpeedKbps")).append(" KB/s\n")
                append("CacheFly: ").append(json.opt("target2SpeedKbps")).append(" KB/s\n")
                append("Bytes read: ").append(json.optLong("bytesRead")).append('\n')
                append("TTFB: ").append(json.opt("ttfbMs")).append(" ms\n")
                append("Reason: ").append(json.optString("reason", "—"))
            }
        }.getOrElse { "Invalid Probe result: ${it.message}" }
    }

    override fun onStart() {
        super.onStart()
        restoreLastJobStatus()
        val filter = IntentFilter(ProbeForegroundService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
        receiverRegistered = true
        refreshQueueStatus()
        mainHandler.removeCallbacks(queueRefresh)
        mainHandler.postDelayed(queueRefresh, 30_000L)
    }

    private fun refreshQueueStatus() {
        if (!ProbeGitHubQueueClient(this).hasCredential()) return
        Thread {
            runCatching { ProbeGitHubQueueClient(this).fetchQueueStatus() }
                .onSuccess { snapshot ->
                    runOnUiThread {
                        val updatedText = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                            .format(Date(snapshot.updatedAtEpochMs))
                        queueStatus.text = "GITHUB PROBE QUEUE\nWaiting: ${snapshot.queued}\nIn progress: ${snapshot.claimed}\nActive total: ${snapshot.queued + snapshot.claimed}\nUpdated: $updatedText"
                    }
                }
                .onFailure { error ->
                    runOnUiThread {
                        if (queueStatus.text.toString().contains("Waiting: —")) {
                            queueStatus.text = "GITHUB PROBE QUEUE\nRefresh failed: ${error.message}"
                        }
                    }
                }
        }.start()
    }

    private fun restoreLastJobStatus() {
        val prefs = getSharedPreferences("probe_runtime_status", MODE_PRIVATE)
        val activeJobId = prefs.getString("active_job_id", null)
        if (!activeJobId.isNullOrBlank()) {
            status.text = prefs.getString(
                "active_job_message",
                "Running GitHub job $activeJobId: Health then Speed"
            )
            return
        }
        val lastResult = prefs.getString("last_job_result", null)
        if (!lastResult.isNullOrBlank()) {
            val jobId = prefs.getString("last_job_id", "—")
            val completedAt = prefs.getLong("last_job_completed_at", 0L)
            val completedText = if (completedAt > 0L) {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                    .format(Date(completedAt))
            } else {
                "—"
            }
            status.text = "LAST GITHUB JOB: $jobId\n" +
                renderResult(lastResult) + "\nCompleted: $completedText"
        }
    }

    override fun onStop() {
        mainHandler.removeCallbacks(queueRefresh)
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
