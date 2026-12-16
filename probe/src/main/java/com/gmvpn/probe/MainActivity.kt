package com.gmvpn.probe

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var configInput: EditText
    private lateinit var tokenInput: EditText
    private var receiverRegistered = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val ready = intent?.getBooleanExtra(
                ProbeForegroundService.EXTRA_READY, false
            ) ?: false
            val message = intent?.getStringExtra(
                ProbeForegroundService.EXTRA_MESSAGE
            ).orEmpty()
            val resultJson = intent?.getStringExtra(
                ProbeForegroundService.EXTRA_RESULT
            )
            status.text = if (resultJson.isNullOrBlank()) {
                if (ready) "READY — $message" else "NOT READY — $message"
            } else {
                renderResult(resultJson)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ProbeCrashLog.install(applicationContext)
        ProbeCrashLog.mark(this, "ACTIVITY_ON_CREATE")
        requestNotificationPermissionIfNeeded()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 48, 40, 40)
        }
        val title = TextView(this).apply {
            text = "GMVPN Probe — sing-box 1.14.9"
            textSize = 21f
        }
        val manualTest = Button(this).apply {
            text = "Manual Test"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, ManualTestActivity::class.java))
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(manualTest, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        status = TextView(this).apply {
            text = "Stopped. Start Probe to verify IranCell and bind this app process to its mobile network."
            textSize = 15f
            setPadding(0, 20, 0, 20)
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
            text = "Run Health Test (8 KiB)"
            setOnClickListener { startTest(ProbeForegroundService.ACTION_TEST_HEALTH) }
        }
        val speed = Button(this).apply {
            text = "Run Speed Test (256 KiB)"
            setOnClickListener { startTest(ProbeForegroundService.ACTION_TEST_SPEED) }
        }
        val stop = Button(this).apply {
            text = "Stop Probe"
            setOnClickListener {
                startProbeService(ProbeForegroundService.ACTION_STOP)
                status.text = "Stopping Probe…"
            }
        }
        val exportLog = Button(this).apply {
            text = "Share crash / diagnostic log"
            setOnClickListener { shareDiagnosticLog() }
        }
        val note = TextView(this).apply {
            text = "Tests run through the pinned sing-box 1.14.9 core over the verified IranCell mobile network. Wi-Fi and the personal VPN are not used as fallback. If cellular binding is lost, the result is INCONCLUSIVE."
            textSize = 12f
            setPadding(0, 16, 0, 0)
        }

        layout.addView(header)
        layout.addView(status)
        layout.addView(tokenInput)
        layout.addView(saveToken)
        layout.addView(configInput)
        layout.addView(start)
        layout.addView(queue)
        layout.addView(health)
        layout.addView(speed)
        layout.addView(stop)
        layout.addView(exportLog)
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
        ProbeCrashLog.mark(this, "UI_ACTION action=$action")
        if (action != ProbeForegroundService.ACTION_STOP && checkSelfPermission(Manifest.permission.READ_PHONE_STATE) !=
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
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            ProbeCrashLog.mark(this, "SERVICE_START_REQUESTED action=$action")
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(this, "SERVICE_START_REQUEST_FAILED action=$action", error)
            throw error
        }
        status.text = when (action) {
            ProbeForegroundService.ACTION_TEST_HEALTH -> "Starting sing-box Health test over IranCell…"
            ProbeForegroundService.ACTION_TEST_SPEED -> "Starting sing-box Speed test over IranCell…"
            ProbeForegroundService.ACTION_QUEUE_START -> "Connecting to GitHub Probe queue over IranCell…"
            ProbeForegroundService.ACTION_STOP -> "Stopping Probe…"
            else -> "Starting cellular-only Probe service…"
        }
    }

    private fun shareDiagnosticLog() {
        ProbeCrashLog.mark(this, "UI_ACTION export_diagnostics")
        val report = ProbeCrashLog.readAll(this)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "GMVPN Probe diagnostic report")
            putExtra(Intent.EXTRA_TEXT, report)
        }
        try {
            // Some Android 12 devices have no registered ACTION_SEND target.
            // Never let an optional export action crash the Probe Activity.
            startActivity(Intent.createChooser(send, "Share Probe diagnostic report"))
            ProbeCrashLog.mark(this, "DIAGNOSTIC_SHARE_CHOOSER_STARTED")
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(this, "DIAGNOSTIC_SHARE_CHOOSER_FAILED", error)
            copyDiagnosticReport(report)
        }
    }

    private fun copyDiagnosticReport(report: String) {
        runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("GMVPN Probe diagnostic report", report))
        }.onSuccess {
            Toast.makeText(this, "Share sheet unavailable. Diagnostic log copied to clipboard.", Toast.LENGTH_LONG).show()
            ProbeCrashLog.mark(this, "DIAGNOSTIC_REPORT_COPIED_TO_CLIPBOARD")
        }.onFailure { error ->
            ProbeCrashLog.recordException(this, "DIAGNOSTIC_CLIPBOARD_FALLBACK_FAILED", error)
            Toast.makeText(this, "Could not share or copy diagnostic log.", Toast.LENGTH_LONG).show()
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
        ProbeCrashLog.mark(this, "ACTIVITY_ON_START")
        val filter = IntentFilter(ProbeForegroundService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
        receiverRegistered = true
        // Rehydrate the last in-process service state when Activity is recreated.
        val snapshot = ProbeForegroundService.currentUiSnapshot()
        status.text = snapshot.resultJson?.let(::renderResult)
            ?: if (snapshot.ready) "READY — ${snapshot.message}" else "NOT READY — ${snapshot.message}"
    }

    override fun onStop() {
        ProbeCrashLog.mark(this, "ACTIVITY_ON_STOP")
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
