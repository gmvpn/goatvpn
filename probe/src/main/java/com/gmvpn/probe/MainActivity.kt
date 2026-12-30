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
        requestRuntimePermissionsIfNeeded()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 48, 40, 40)
        }
        val title = TextView(this).apply {
            text = "GMVPN Probe — Hiddify Core"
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
            text = "Stopped. Start Probe to verify direct Wi-Fi or mobile Internet and bind this app process to that network."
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
            hint = "Fine-grained GitHub token (Issues: Read/Write + Actions: Read)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setPadding(18, 14, 18, 14)
        }
        val saveToken = Button(this).apply {
            text = "Save encrypted GitHub token"
            setOnClickListener {
                val token = tokenInput.text?.toString()?.trim().orEmpty()
                if (token.isBlank()) {
                    status.text = "Enter a GitHub token with Issues read/write and Actions read."
                } else {
                    runCatching { ProbeSecureStore(this@MainActivity).saveToken(token) }
                        .onSuccess {
                            tokenInput.text?.clear()
                            status.text = "Token encrypted and saved. Account and Issues/Actions permissions will be verified when connecting."
                        }
                        .onFailure {
                            status.text = "Could not save Probe token: ${it.message}"
                        }
                }
            }
        }
        val start = Button(this).apply {
            text = "Start Probe — Wi-Fi or mobile Internet"
            setOnClickListener { startProbeService(ProbeForegroundService.ACTION_START) }
        }
        val queue = Button(this).apply {
            text = "Connect to GitHub Probe queue + backend watchdog"
            setOnClickListener {
                if (!ProbeGitHubQueueClient(this@MainActivity).hasCredential()) {
                    status.text = "Save a GitHub token with Issues read/write and Actions read before connecting."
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
            text = "Run combined Health + Speed Test (512 KiB)"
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
            text = "All proxy tests run through the pinned Hiddify Core in isolated workers over a verified direct Wi-Fi or mobile network. The GitHub queue and backend scheduler watchdog run independently of Core initialization. VPN networks are excluded; if the verified network binding is lost, the result is INCONCLUSIVE."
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
        val intent = Intent(this, ProbeForegroundService::class.java)
            .setAction(action)
        if (shareLink != null) {
            intent.putExtra(ProbeForegroundService.EXTRA_CONFIG, shareLink)
        }
        if (action == ProbeForegroundService.ACTION_TEST_SPEED) {
            intent.putExtra(ProbeForegroundService.EXTRA_COMBINED_TEST, true)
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
            ProbeForegroundService.ACTION_TEST_HEALTH -> "Starting Hiddify Core Health test over verified direct network…"
            ProbeForegroundService.ACTION_TEST_SPEED -> "Starting Hiddify Core Speed test over verified direct network…"
            ProbeForegroundService.ACTION_QUEUE_START -> "Connecting to GitHub; verifying @gmvpn identity and Issues/Actions permissions over verified direct network…"
            ProbeForegroundService.ACTION_STOP -> "Stopping Probe…"
            else -> "Starting Probe on Wi-Fi or mobile Internet…"
        }
    }

    private fun shareDiagnosticLog() {
        // Avoid ACTION_SEND/Chooser: on some Android builds the resolver handoff
        // crashes or terminates this standalone Probe activity.
        ProbeCrashLog.mark(this, "UI_ACTION copy_diagnostics")
        val report = ProbeCrashLog.readAll(this)
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("GMVPN Probe diagnostic report", report))
            Toast.makeText(this, "Diagnostic log copied. Paste it into the chat.", Toast.LENGTH_LONG).show()
            ProbeCrashLog.mark(this, "DIAGNOSTIC_REPORT_COPIED chars=${report.length}")
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(this, "DIAGNOSTIC_CLIPBOARD_COPY_FAILED", error)
            status.text = "Could not copy diagnostic log: ${error.javaClass.simpleName}"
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

    private fun requestRuntimePermissionsIfNeeded() {
        val requested = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED
        ) {
            requested += Manifest.permission.READ_PHONE_STATE
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requested += Manifest.permission.POST_NOTIFICATIONS
        }
        if (requested.isNotEmpty()) {
            requestPermissions(requested.toTypedArray(), REQUEST_RUNTIME_PERMISSIONS)
        }
    }

    companion object {
        private const val REQUEST_RUNTIME_PERMISSIONS = 100
    }
}
