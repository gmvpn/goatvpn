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
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/**
 * Standalone manual proxy speed test UI.
 *
 * The actual test is delegated to the existing Probe service pipeline, which
 * runs Health and Download through the embedded sing-box SOCKS runtime.
 */
class ManualTestActivity : Activity() {
    private lateinit var configInput: EditText
    private lateinit var testButton: Button
    private lateinit var status: TextView
    private lateinit var result: TextView
    private lateinit var diagnostics: TextView
    private var receiverRegistered = false

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val resultJson = intent?.getStringExtra(ProbeForegroundService.EXTRA_RESULT)
            if (!resultJson.isNullOrBlank()) {
                status.text = "Test finished"
                result.text = renderResult(resultJson)
                testButton.isEnabled = true
                testButton.text = "Test again"
                refreshDiagnostics()
                return
            }

            val ready = intent?.getBooleanExtra(ProbeForegroundService.EXTRA_READY, false) ?: false
            val message = intent?.getStringExtra(ProbeForegroundService.EXTRA_MESSAGE).orEmpty()
            if (message.isNotBlank()) {
                status.text = message
            } else if (ready && status.text.toString().startsWith("Waiting")) {
                status.text = "IranCell verified. Starting test…"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ProbeCrashLog.install(applicationContext)
        ProbeCrashLog.mark(this, "MANUAL_TEST_ACTIVITY_ON_CREATE")

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 36, 36, 36)
        }
        val heading = TextView(this).apply {
            text = "Manual Test"
            textSize = 24f
            setPadding(0, 0, 0, 18)
        }
        val description = TextView(this).apply {
            text = "Paste a VLESS, VMess, Trojan, Shadowsocks or Hysteria2 share URL. Health and Download run through the Probe sing-box engine."
            textSize = 14f
            setPadding(0, 0, 0, 16)
        }
        configInput = EditText(this).apply {
            hint = "Paste config URL here"
            minLines = 3
            maxLines = 5
            gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setPadding(18, 14, 18, 14)
        }
        testButton = Button(this).apply {
            text = "Test"
            setOnClickListener { startManualTest() }
        }
        status = TextView(this).apply {
            text = "Waiting for a config URL."
            textSize = 14f
            setPadding(0, 18, 0, 10)
        }
        result = TextView(this).apply {
            text = "Test result will appear here."
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(0, 8, 0, 20)
        }
        val logHeading = TextView(this).apply {
            text = "Diagnostic log"
            textSize = 18f
            setPadding(0, 18, 0, 6)
        }
        diagnostics = TextView(this).apply {
            text = "Press Refresh log to load diagnostics."
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(8, 8, 8, 8)
        }
        val logActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val refreshLog = Button(this).apply {
            text = "Refresh log"
            setOnClickListener { refreshDiagnostics() }
        }
        val shareLog = Button(this).apply {
            text = "Share log"
            setOnClickListener { shareDiagnostics() }
        }
        logActions.addView(refreshLog, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        logActions.addView(shareLog, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val back = Button(this).apply {
            text = "Back"
            setOnClickListener { finish() }
        }

        content.addView(heading)
        content.addView(description)
        content.addView(configInput)
        content.addView(testButton)
        content.addView(status)
        content.addView(result)
        content.addView(logHeading)
        content.addView(logActions)
        content.addView(diagnostics)
        content.addView(back)

        val scroll = ScrollView(this).apply { addView(content) }
        setContentView(scroll)
    }

    private fun startManualTest() {
        val shareLink = configInput.text?.toString()?.trim().orEmpty()
        if (shareLink.isBlank()) {
            status.text = "Paste a proxy config URL first."
            return
        }

        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.READ_PHONE_STATE), REQUEST_PHONE_STATE)
            status.text = "Grant Phone permission, then press Test again."
            return
        }

        ProbeCrashLog.mark(this, "MANUAL_TEST_UI_REQUEST type=SPEED")
        testButton.isEnabled = false
        testButton.text = "Testing…"
        status.text = "Queued. If an automatic config is running, this test will start after that config finishes."
        result.text = "The test result will appear here when the sing-box download finishes."
        refreshDiagnostics()

        val serviceIntent = Intent(this, ProbeForegroundService::class.java)
            .setAction(ProbeForegroundService.ACTION_TEST_SPEED)
            .putExtra(ProbeForegroundService.EXTRA_CONFIG, shareLink)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
        } catch (error: Exception) {
            ProbeCrashLog.recordException(this, "MANUAL_TEST_SERVICE_START_FAILED", error)
            testButton.isEnabled = true
            testButton.text = "Test"
            status.text = "Could not start Probe test: ${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            refreshDiagnostics()
        }
    }

    private fun refreshDiagnostics() {
        if (!::diagnostics.isInitialized) return
        diagnostics.text = "File: ${ProbeCrashLog.logFilePath(this)}\n\n" +
            ProbeCrashLog.readTail(this, 40_000)
    }

    private fun shareDiagnostics() {
        ProbeCrashLog.mark(this, "UI_ACTION manual_test_export_diagnostics")
        val report = ProbeCrashLog.readAll(this)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "GMVPN Probe diagnostic report")
            putExtra(Intent.EXTRA_TEXT, report)
        }
        try {
            // A missing ACTION_SEND handler must not terminate the manual-test screen.
            startActivity(Intent.createChooser(send, "Share Probe diagnostic report"))
            ProbeCrashLog.mark(this, "MANUAL_DIAGNOSTIC_SHARE_CHOOSER_STARTED")
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(this, "MANUAL_DIAGNOSTIC_SHARE_CHOOSER_FAILED", error)
            copyDiagnosticReport(report)
        }
    }

    private fun copyDiagnosticReport(report: String) {
        runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("GMVPN Probe diagnostic report", report))
        }.onSuccess {
            Toast.makeText(this, "Share sheet unavailable. Diagnostic log copied to clipboard.", Toast.LENGTH_LONG).show()
            ProbeCrashLog.mark(this, "MANUAL_DIAGNOSTIC_REPORT_COPIED_TO_CLIPBOARD")
        }.onFailure { error ->
            ProbeCrashLog.recordException(this, "MANUAL_DIAGNOSTIC_CLIPBOARD_FALLBACK_FAILED", error)
            Toast.makeText(this, "Could not share or copy diagnostic log.", Toast.LENGTH_LONG).show()
        }
    }

    private fun renderResult(raw: String): String = runCatching {
        val json = JSONObject(raw)
        buildString {
            append("STATUS: ").append(json.optString("status", "UNKNOWN")).append('\n')
            append("TEST: ").append(json.optString("type", "SPEED")).append('\n')
            append("Selected target: ").append(json.optString("selectedTarget", "—")).append('\n')
            append("Proxy speed: ").append(json.opt("speedKbps") ?: "—").append(" KB/s\n")
            append("Cloudflare: ").append(json.opt("target1SpeedKbps") ?: "—").append(" KB/s\n")
            append("CacheFly: ").append(json.opt("target2SpeedKbps") ?: "—").append(" KB/s\n")
            append("Direct control speed: ").append(json.opt("directSpeedKbps") ?: "—").append(" KB/s\n")
            append("Bytes read: ").append(json.optLong("bytesRead", 0L)).append('\n')
            append("TTFB: ").append(json.opt("ttfbMs") ?: "—").append(" ms\n")
            append("Reason: ").append(json.optString("reason").ifBlank { "—" })
        }
    }.getOrElse { "Could not parse Probe result: ${it.message}" }

    override fun onStart() {
        super.onStart()
        ProbeCrashLog.mark(this, "MANUAL_TEST_ACTIVITY_ON_START")
        val filter = IntentFilter(ProbeForegroundService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
        receiverRegistered = true
        val snapshot = ProbeForegroundService.currentUiSnapshot()
        if (!snapshot.resultJson.isNullOrBlank()) {
            status.text = "Latest Probe test result"
            result.text = renderResult(snapshot.resultJson)
            testButton.isEnabled = true
            testButton.text = "Test again"
        } else if (snapshot.message.isNotBlank()) {
            status.text = snapshot.message
        }
        refreshDiagnostics()
    }

    override fun onStop() {
        ProbeCrashLog.mark(this, "MANUAL_TEST_ACTIVITY_ON_STOP")
        if (receiverRegistered) {
            unregisterReceiver(statusReceiver)
            receiverRegistered = false
        }
        super.onStop()
    }

    companion object {
        private const val REQUEST_PHONE_STATE = 301
    }
}
