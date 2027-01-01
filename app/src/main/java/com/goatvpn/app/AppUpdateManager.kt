package com.goatvpn.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal data class AvailableAppUpdate(
    val versionCode: Long,
    val versionName: String,
    val mandatory: Boolean,
    val sha256: String,
    val downloadUrl: String,
    val releaseNotes: String
)

internal object AppUpdateManager {
    private const val PREFS = "goatvpn_settings"
    private const val KEY_MANDATORY = "update_mandatory"
    private const val MANIFEST_URL =
        "https://raw.githubusercontent.com/gmvpn/-goatvpn-updates/main/update.json"
    private val manifestHttp = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
    private val downloadHttp = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.MINUTES)
        .build()

    fun isMandatoryUpdate(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_MANDATORY, false)) return false
        val target = prefs.getLong("update_available_version_code", 0L)
        val installed = if (Build.VERSION.SDK_INT >= 28) {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionCode.toLong()
        }
        return target > installed
    }

    suspend fun check(context: Context): AvailableAppUpdate? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(MANIFEST_URL)
            .header("Cache-Control", "no-cache")
            .build()
        manifestHttp.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Update manifest HTTP ${response.code}" }
            val body = response.body?.string() ?: error("Empty update manifest")
            val json = JSONObject(body)
            val update = AvailableAppUpdate(
                versionCode = json.getLong("versionCode"),
                versionName = json.getString("versionName"),
                mandatory = json.optBoolean("mandatory", false),
                sha256 = json.getString("sha256").lowercase(),
                downloadUrl = json.getString("downloadUrl"),
                releaseNotes = json.optString("releaseNotes", "")
            )
            require(update.versionCode > 0L)
            require(update.sha256.matches(Regex("[a-f0-9]{64}"))) { "Invalid update SHA-256" }
            require(update.downloadUrl.startsWith("https://")) { "Update URL must use HTTPS" }
            val installed = if (Build.VERSION.SDK_INT >= 28) {
                context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0).versionCode.toLong()
            }
            val available = update.takeIf { it.versionCode > installed }
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.edit()
                .putBoolean(KEY_MANDATORY, available?.mandatory == true)
                .putLong("update_available_version_code", available?.versionCode ?: 0L)
                .putString("update_available_version_name", available?.versionName)
                .putString("update_available_sha256", available?.sha256)
                .putString("update_available_url", available?.downloadUrl)
                .putString("update_available_notes", available?.releaseNotes)
                .apply()
            available
        }
    }

    fun cachedUpdate(context: Context): AvailableAppUpdate? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val code = prefs.getLong("update_available_version_code", 0L)
        val name = prefs.getString("update_available_version_name", null) ?: return null
        val sha = prefs.getString("update_available_sha256", null) ?: return null
        val url = prefs.getString("update_available_url", null) ?: return null
        if (code <= 0L || sha.isBlank() || url.isBlank()) return null
        val installed = if (Build.VERSION.SDK_INT >= 28) {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionCode.toLong()
        }
        if (code <= installed) return null
        return AvailableAppUpdate(
            versionCode = code,
            versionName = name,
            mandatory = prefs.getBoolean(KEY_MANDATORY, false),
            sha256 = sha,
            downloadUrl = url,
            releaseNotes = prefs.getString("update_available_notes", "") ?: ""
        )
    }

    suspend fun downloadAndInstall(
        context: Context,
        update: AvailableAppUpdate,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
            val request = Request.Builder().url(update.downloadUrl).build()
            val apk = File(context.cacheDir, "goatvpn-update.apk")
            downloadHttp.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "APK download HTTP ${response.code}" }
                val body = response.body ?: error("Empty APK download")
                val totalBytes = body.contentLength()
                var downloadedBytes = 0L
                body.byteStream().use { input ->
                    apk.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            downloadedBytes += count
                            withContext(kotlinx.coroutines.Dispatchers.Main) {
                                onProgress(downloadedBytes, totalBytes)
                            }
                        }
                        output.flush()
                    }
                }
                check(downloadedBytes > 0L) { "Downloaded APK is empty" }
            }
            val digest = MessageDigest.getInstance("SHA-256")
            val actual = apk.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
            check(actual.equals(update.sha256, ignoreCase = true)) {
                "Downloaded APK failed SHA-256 verification"
            }
            val uri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", apk
            )
            val install = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(install)
        }

    fun requestInstallPermission(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}

@Composable
internal fun AppUpdateGate(
    onCheckFinished: () -> Unit,
    onDisconnectRequested: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var update by remember { mutableStateOf<AvailableAppUpdate?>(null) }
    var showDialog by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf(false) }
    var downloadedBytes by remember { mutableStateOf(0L) }
    var totalBytes by remember { mutableStateOf(-1L) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var installPermissionMissing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        try {
            update = AppUpdateManager.check(context)
            showDialog = update != null
        } catch (_: Exception) {
            update = AppUpdateManager.cachedUpdate(context)
            showDialog = update != null
        } finally {
            onCheckFinished()
        }
    }

    val current = update
    if (showDialog && current != null) {
        AlertDialog(
            onDismissRequest = { },
            properties = DialogProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false
            ),
            title = { Text("Update available") },
            text = {
                androidx.compose.foundation.layout.Column {
                    Text(
                        "Version ${current.versionName}",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        if (current.mandatory) {
                            "This required update must be installed before connecting."
                        } else {
                            "A new GoatVPN version is ready to install."
                        }
                    )
                    if (!downloading && current.releaseNotes.isNotBlank()) {
                        androidx.compose.foundation.layout.Spacer(
                            androidx.compose.ui.Modifier.height(10.dp)
                        )
                        Text(current.releaseNotes)
                    }
                    if (downloading) {
                        androidx.compose.foundation.layout.Spacer(
                            androidx.compose.ui.Modifier.height(12.dp)
                        )
                        val progress = if (totalBytes > 0L) {
                            (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                        } else null
                        if (progress == null) {
                            LinearProgressIndicator(modifier = androidx.compose.ui.Modifier.fillMaxWidth())
                        } else {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = androidx.compose.ui.Modifier.fillMaxWidth()
                            )
                        }
                        androidx.compose.foundation.layout.Spacer(
                            androidx.compose.ui.Modifier.height(6.dp)
                        )
                        Text(
                            if (progress == null) {
                                "Downloading update… ${formatUpdateBytes(downloadedBytes)}"
                            } else {
                                "${(progress * 100).toInt()}%  •  ${formatUpdateBytes(downloadedBytes)} / ${formatUpdateBytes(totalBytes)}"
                            },
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (installPermissionMissing) {
                        androidx.compose.foundation.layout.Spacer(
                            androidx.compose.ui.Modifier.height(8.dp)
                        )
                        Text("Allow GoatVPN to install updates, then return and tap Update.")
                    }
                    errorMessage?.let {
                        androidx.compose.foundation.layout.Spacer(
                            androidx.compose.ui.Modifier.height(8.dp)
                        )
                        Text(it, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !downloading,
                    onClick = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                            !context.packageManager.canRequestPackageInstalls()
                        ) {
                            installPermissionMissing = true
                            AppUpdateManager.requestInstallPermission(context)
                        } else {
                            installPermissionMissing = false
                            scope.launch {
                                downloading = true
                                downloadedBytes = 0L
                                totalBytes = -1L
                                errorMessage = null
                                try {
                                    AppUpdateManager.downloadAndInstall(context, current) { downloaded, total ->
                                        downloadedBytes = downloaded
                                        totalBytes = total
                                    }
                                } catch (error: Exception) {
                                    errorMessage = error.message ?: "Update installation failed."
                                } finally {
                                    downloading = false
                                }
                            }
                        }
                    }
                ) {
                    Text(
                        when {
                            downloading -> "Downloading..."
                            installPermissionMissing -> "Check permission"
                            else -> "Update"
                        }
                    )
                }
            },
            dismissButton = {
                if (current.mandatory) {
                    TextButton(onClick = onDisconnectRequested) {
                        Text("Disconnect VPN")
                    }
                } else {
                    TextButton(onClick = { showDialog = false }) {
                        Text("Not now")
                    }
                }
            }
        )
    }
}


private fun formatUpdateBytes(bytes: Long): String {
    if (bytes < 1024L) return "${bytes} B"
    val kib = bytes / 1024.0
    if (kib < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kib)
    return String.format(java.util.Locale.US, "%.1f MB", kib / 1024.0)
}
