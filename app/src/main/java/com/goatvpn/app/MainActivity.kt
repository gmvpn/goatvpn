package com.goatvpn.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Drawable
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.provider.Settings
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.DataUsage
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.goatvpn.app.data.ConfigRepository
import android.util.Log

private data class AppInfo(
    val name: String,
    val packageName: String,
    val icon: Drawable
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        DiagnosticLogger.initialize(applicationContext)
        DiagnosticLogger.beginSession(applicationContext)
        DiagnosticLogger.record(
            category = "SYSTEM",
            event = "MAIN_ACTIVITY_CREATED",
            module = "MainActivity",
            fields = mapOf("sdk" to android.os.Build.VERSION.SDK_INT)
        )
        MaintenanceWorkScheduler.ensureScheduled(applicationContext)

        setContent {
            GoatVPNApp()
        }
    }
}

@Composable
fun GoatVPNApp() {
    val context = LocalContext.current

    var darkMode by remember { mutableStateOf(true) }
    var showPerApp by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var vpnStatus by remember {
        mutableStateOf(GoatVpnService.getCurrentStatus())
    }

    var downloadSpeed by remember { mutableLongStateOf(0L) }
    var uploadSpeed by remember { mutableLongStateOf(0L) }
    var totalUsage by remember { mutableLongStateOf(0L) }
    var connectionDuration by remember { mutableLongStateOf(0L) }
    var lastBackPressedAt by remember { mutableLongStateOf(0L) }
    var updateCheckFinished by remember { mutableStateOf(false) }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    GoatVpnService.ACTION_VPN_STATUS -> {
                        vpnStatus = intent.getStringExtra(
                            GoatVpnService.EXTRA_STATUS
                        ) ?: GoatVpnService.STATUS_DISCONNECTED

                        message = when (vpnStatus) {
                            GoatVpnService.STATUS_DISCONNECTED -> ""
                            GoatVpnService.STATUS_STOP_FAILED ->
                                "VPN shutdown is incomplete. Tap to retry disconnect."
                            else -> message
                        }
                    }

                    GoatVpnService.ACTION_VPN_STATS -> {
                        downloadSpeed = intent.getLongExtra(
                            GoatVpnService.EXTRA_DOWNLOAD_SPEED, 0L
                        )
                        uploadSpeed = intent.getLongExtra(
                            GoatVpnService.EXTRA_UPLOAD_SPEED, 0L
                        )
                        totalUsage = intent.getLongExtra(
                            GoatVpnService.EXTRA_TOTAL_USAGE, 0L
                        )
                        connectionDuration = intent.getLongExtra(
                            GoatVpnService.EXTRA_DURATION, 0L
                        )
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(GoatVpnService.ACTION_VPN_STATUS)
            addAction(GoatVpnService.ACTION_VPN_STATS)
        }

        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        onDispose {
            context.unregisterReceiver(receiver)
        }
    }

    val configRepository = remember {
        ConfigRepository(context)
    }

    val scope = rememberCoroutineScope()

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val serviceIntent = Intent(context, GoatVpnService::class.java)
            ContextCompat.startForegroundService(context, serviceIntent)
            vpnStatus = GoatVpnService.STATUS_STARTING
            message = "Starting VPN..."
        } else {
            message = "VPN permission denied"
        }
    }

    val preferences = remember {
        context.getSharedPreferences(
            "goatvpn_settings",
            Context.MODE_PRIVATE
        )
    }

    var showBackgroundMaintenanceInfo by remember {
        mutableStateOf(
            !preferences.getBoolean("background_maintenance_info_dismissed", false)
        )
    }

    var selectedPackages by remember {
        val storedSelection = preferences.getStringSet("selected_apps", emptySet())
            ?.toSet() ?: emptySet()
        val safeSelection = storedSelection.filterNot { it == context.packageName }.toSet()
        if (safeSelection != storedSelection) {
            preferences.edit().putStringSet("selected_apps", safeSelection).apply()
        }
        mutableStateOf(safeSelection)
    }
    var perAppMode by remember {
        mutableStateOf((preferences.getString("per_app_mode", "EXCLUDE") ?: "EXCLUDE").uppercase(java.util.Locale.ROOT))
    }
    var systemProxyEnabled by remember {
        mutableStateOf(preferences.getBoolean("system_proxy_enabled", false))
    }

    BackHandler {
        if (showDiagnostics) {
            showDiagnostics = false
        } else if (showPerApp) {
            showPerApp = false
        } else {
            val now = System.currentTimeMillis()
            if (now - lastBackPressedAt < 2000L) {
                (context as? ComponentActivity)?.finish()
            } else {
                lastBackPressedAt = now
                Toast.makeText(
                    context,
                    "Press back again to exit",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    val colors = if (darkMode) darkColorScheme() else lightColorScheme()

    MaterialTheme(colorScheme = colors) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            if (showPerApp) {
                PerAppScreen(
                    selectedPackages = selectedPackages,
                    mode = perAppMode,
                    onModeChange = { mode ->
                        // Commit mode together with the package selection on Save.
                        perAppMode = mode
                    },
                    onSelectionSave = { newSelection ->
                        val committedSelection = newSelection
                            .filterNot { it == context.packageName }
                            .toSet()
                        preferences.edit()
                            .putString("per_app_mode", perAppMode)
                            .putBoolean("per_app_settings_configured", true)
                            .putStringSet("selected_apps", committedSelection)
                            .apply()
                        selectedPackages = committedSelection
                        if (GoatVpnService.isVpnServiceActive()) {
                            ContextCompat.startForegroundService(
                                context,
                                Intent(context, GoatVpnService::class.java)
                                    .setAction(GoatVpnService.ACTION_REAPPLY_TUN_SETTINGS)
                                    .putExtra("reason", "PER_APP_ROUTING_CHANGED")
                            )
                        }
                        showPerApp = false
                    },
                    onBack = {
                        perAppMode = preferences.getString("per_app_mode", "EXCLUDE") ?: "EXCLUDE"
                        showPerApp = false
                    }
                )
            } else if (showDiagnostics) {
                DiagnosticsScreen(
                    onBack = { showDiagnostics = false }
                )
            } else {
                HomeScreen(
                    darkMode = darkMode,
                    onThemeChange = { darkMode = !darkMode },
                    systemProxyEnabled = systemProxyEnabled,
                    systemProxyAvailable = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q,
                    onSystemProxyChange = { enabled ->
                        systemProxyEnabled = enabled
                        preferences.edit().putBoolean("system_proxy_enabled", enabled).apply()
                        if (GoatVpnService.isVpnServiceActive()) {
                            ContextCompat.startForegroundService(
                                context,
                                Intent(context, GoatVpnService::class.java)
                                    .setAction(GoatVpnService.ACTION_REAPPLY_TUN_SETTINGS)
                                    .putExtra("reason", "SYSTEM_PROXY_SETTING_CHANGED")
                            )
                        }
                    },
                    onPerAppClick = {
                        showPerApp = true
                    },
                    onDiagnosticsClick = {
                        showDiagnostics = true
                    },
                    message = message,
                    vpnStatus = vpnStatus,
                    downloadSpeed = downloadSpeed,
                    uploadSpeed = uploadSpeed,
                    totalUsage = totalUsage,
                    connectionDuration = connectionDuration,
                    onConnectClick = connectClick@{
                        val isDisconnectRequest = vpnStatus in setOf(
                            GoatVpnService.STATUS_CORE_RUNNING,
                            GoatVpnService.STATUS_STARTING,
                            GoatVpnService.STATUS_STOPPING,
                            GoatVpnService.STATUS_FAILED,
                            GoatVpnService.STATUS_STOP_FAILED
                        )
                        // Mandatory updates may block a new tunnel, never teardown of an existing one.
                        if (!isDisconnectRequest && !updateCheckFinished) {
                            message = "Checking for updates..."
                            return@connectClick
                        }
                        if (!isDisconnectRequest && AppUpdateManager.isMandatoryUpdate(context)) {
                            message = "A required update must be installed before connecting."
                            return@connectClick
                        }
                        DiagnosticLogger.record(
                            category = "VPN",
                            event = if (
                                vpnStatus == GoatVpnService.STATUS_CORE_RUNNING ||
                                vpnStatus == GoatVpnService.STATUS_STARTING ||
                                vpnStatus == GoatVpnService.STATUS_STOPPING ||
                                vpnStatus == GoatVpnService.STATUS_STOP_FAILED
                            ) "DISCONNECT_REQUESTED" else "CONNECT_REQUESTED",
                            module = "MainActivity",
                            fields = mapOf("previousStatus" to vpnStatus)
                        )
                        if (
                            vpnStatus == GoatVpnService.STATUS_CORE_RUNNING ||
                            vpnStatus == GoatVpnService.STATUS_STARTING ||
                            vpnStatus == GoatVpnService.STATUS_FAILED ||
                            vpnStatus == GoatVpnService.STATUS_STOP_FAILED
                        ) {
                            message = "Disconnecting VPN..."
                            val stopIntent = Intent(
                                context,
                                GoatVpnService::class.java
                            ).setAction(GoatVpnService.ACTION_STOP_VPN)
                            context.startService(stopIntent)
                        } else if (vpnStatus == GoatVpnService.STATUS_STOPPING) {
                            message = "Disconnecting VPN..."
                        } else {

                            message = "Checking local configs..."

                            scope.launch {
                                try {
                                    // اول دیتابیس محلی را بررسی می‌کنیم
                                    val localCount = configRepository.getConfigCount()

                                    Log.i(
                                        "GoatVPN",
                                        "CONNECT_LOCAL_CONFIG_COUNT=$localCount"
                                    )
                                    DiagnosticLogger.record(
                                        category = "VPN",
                                        event = "CONNECT_LOCAL_POOL_CHECK",
                                        module = "MainActivity",
                                        fields = mapOf("localConfigCount" to localCount, "poolLimit" to 50)
                                    )

                                    if (localCount > 0) {

                                        Log.i(
                                            "GoatVPN",
                                            "CONNECT_STARTING_WITH_LOCAL_CONFIGS"
                                        )

                                        // شروع VPN بدون انتظار برای Backend
                                        val permissionIntent = VpnService.prepare(context)

                                        if (permissionIntent == null) {

                                            val serviceIntent = Intent(
                                                context,
                                                GoatVpnService::class.java
                                            )

                                            ContextCompat.startForegroundService(
                                                context,
                                                serviceIntent
                                            )
                                            vpnStatus = GoatVpnService.STATUS_STARTING

                                            message = "Starting VPN with saved configs..."

                                        } else {

                                            vpnPermissionLauncher.launch(
                                                permissionIntent
                                            )

                                            message = "Requesting VPN permission..."
                                        }

                                        // دریافت کانفیگ‌های جدید در پس‌زمینه
                                        scope.launch {
                                            try {
                                                Log.i(
                                                    "GoatVPN",
                                                    "BACKGROUND_CONFIG_FETCH_STARTED"
                                                )

                                                val result =
                                                    configRepository.fillConfigPool()

                                                result.onSuccess { added ->
                                                    Log.i(
                                                        "GoatVPN",
                                                        "BACKGROUND_CONFIG_FETCH_SUCCESS added=$added"
                                                    )
                                                }.onFailure { error ->
                                                    Log.w(
                                                        "GoatVPN",
                                                        "BACKGROUND_CONFIG_FETCH_FAILED",
                                                        error
                                                    )
                                                }

                                            } catch (error: Exception) {
                                                Log.e(
                                                    "GoatVPN",
                                                    "BACKGROUND_CONFIG_FETCH_EXCEPTION",
                                                    error
                                                )
                                            }
                                        }

                                        return@launch
                                    }

                                    // اگر دیتابیس خالی بود، از Backend کانفیگ می‌گیریم
                                    Log.w(
                                        "GoatVPN",
                                        "NO_LOCAL_CONFIGS_TRYING_BACKEND"
                                    )

                                    message = "No local configs. Fetching from server..."

                                    val result = configRepository.fillConfigPool()

                                    result.onSuccess { added ->
                                        Log.i(
                                            "GoatVPN",
                                            "CONNECT_CONFIG_FETCH_SUCCESS added=$added"
                                        )
                                    }.onFailure { error ->
                                        Log.e(
                                            "GoatVPN",
                                            "CONNECT_CONFIG_FETCH_FAILED",
                                            error
                                        )
                                    }

                                    val syncError = result.exceptionOrNull()
                                    val newCount = configRepository.getConfigCount()

                                    Log.i(
                                        "GoatVPN",
                                        "CONNECT_CONFIG_COUNT_AFTER_FETCH=$newCount"
                                    )

                                    if (newCount <= 0) {
                                        val connectivityManager =
                                            context.getSystemService(
                                                Context.CONNECTIVITY_SERVICE
                                            ) as? ConnectivityManager

                                        val anotherVpnActive =
                                            connectivityManager?.allNetworks?.any { network ->
                                                connectivityManager.getNetworkCapabilities(network)
                                                    ?.hasTransport(
                                                        NetworkCapabilities.TRANSPORT_VPN
                                                    ) == true
                                            } == true

                                        vpnStatus = GoatVpnService.STATUS_DISCONNECTED
                                        message = when {
                                            anotherVpnActive -> {
                                                "Another VPN is active. Turn it off, check your internet connection, and try again."
                                            }

                                            syncError != null -> {
                                                "Connection failed. Check your internet connection and try again."
                                            }

                                            else -> {
                                                "No configs are currently available. Please try again later."
                                            }
                                        }

                                        Log.w(
                                            "GoatVPN",
                                            "CONNECT_ABORTED_NO_CONFIGS anotherVpnActive=$anotherVpnActive " +
                                                "syncFailed=${syncError != null}"
                                        )
                                        return@launch
                                    }

                                    val permissionIntent = VpnService.prepare(context)

                                    if (permissionIntent == null) {

                                        val serviceIntent = Intent(
                                            context,
                                            GoatVpnService::class.java
                                        )

                                        ContextCompat.startForegroundService(
                                            context,
                                            serviceIntent
                                        )
                                        vpnStatus = GoatVpnService.STATUS_STARTING

                                        message = "Starting VPN..."

                                    } else {

                                        vpnPermissionLauncher.launch(
                                            permissionIntent
                                        )

                                        message = "Requesting VPN permission..."
                                    }

                                } catch (error: Exception) {

                                    Log.e(
                                        "GoatVPN",
                                        "CONNECT_PREPARATION_FAILED",
                                        error
                                    )

                                    message = "Connection preparation failed: ${error.message}"
                                }
                            }
                        }
                    }
                )
            }

            if (showBackgroundMaintenanceInfo) {
                AlertDialog(
                    onDismissRequest = {
                        preferences.edit()
                            .putBoolean("background_maintenance_info_dismissed", true)
                            .apply()
                        showBackgroundMaintenanceInfo = false
                    },
                    title = {
                        Text("Background maintenance")
                    },
                    text = {
                        Text(
                            "GoatVPN schedules hourly config updates and health checks even when the app screen is closed. " +
                                "For better reliability, allow background activity and set GoatVPN battery use to " +
                                "Unrestricted / No restrictions in your phone settings. On Xiaomi/MIUI, also enable " +
                                "Autostart for GoatVPN if that option is available.\n\n" +
                                "These settings are optional. Skipping this message does not block VPN connection. " +
                                "Android may still delay background work, and Force Stop pauses it until you open GoatVPN again."
                        )
                    },
                    confirmButton = {
                        Row {
                            TextButton(
                                onClick = {
                                    val settingsIntent = Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                                    ).apply {
                                        data = android.net.Uri.parse("package:${context.packageName}")
                                    }
                                    runCatching {
                                        context.startActivity(settingsIntent)
                                    }.onFailure { error ->
                                        Log.w("GoatVPN", "APP_BATTERY_SETTINGS_OPEN_FAILED", error)
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                            )
                                        }
                                    }
                                }
                            ) {
                                Text("Battery settings")
                            }
                            TextButton(
                                onClick = {
                                    preferences.edit()
                                        .putBoolean("background_maintenance_info_dismissed", true)
                                        .apply()
                                    showBackgroundMaintenanceInfo = false
                                }
                            ) {
                                Text("Got it")
                            }
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = {
                                preferences.edit()
                                    .putBoolean("background_maintenance_info_dismissed", true)
                                    .apply()
                                showBackgroundMaintenanceInfo = false
                            }
                        ) {
                            Text("Not now")
                        }
                    }
                )
            }
        }
        AppUpdateGate(
            onCheckFinished = { updateCheckFinished = true },
            onDisconnectRequested = {
                if (vpnStatus in setOf(
                        GoatVpnService.STATUS_CORE_RUNNING,
                        GoatVpnService.STATUS_STARTING,
                        GoatVpnService.STATUS_FAILED,
                        GoatVpnService.STATUS_STOP_FAILED
                    )
                ) {
                    context.startService(
                        Intent(context, GoatVpnService::class.java)
                            .setAction(GoatVpnService.ACTION_STOP_VPN)
                    )
                }
            }
        )
    }
}

@Composable
fun PerAppScreen(
    selectedPackages: Set<String>,
    mode: String,
    onModeChange: (String) -> Unit,
    onSelectionSave: (Set<String>) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current

    var installedApps by remember {
        mutableStateOf<List<AppInfo>>(emptyList())
    }

    var appsLoading by remember {
        mutableStateOf(true)
    }

    // دریافت اطلاعات اپ‌ها در پس‌زمینه تا UI منتظر PackageManager نماند
    LaunchedEffect(context) {
        appsLoading = true

        installedApps = withContext(Dispatchers.IO) {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }

            context.packageManager
                .queryIntentActivities(intent, 0)
                .mapNotNull { info ->
                    val packageName = info.activityInfo.packageName

                    if (packageName == context.packageName) {
                        null
                    } else {
                        try {
                            AppInfo(
                                name = info.loadLabel(context.packageManager).toString(),
                                packageName = packageName,
                                icon = info.loadIcon(context.packageManager)
                            )
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
                .distinctBy { it.packageName }
                .sortedBy { it.name.lowercase() }
        }

        appsLoading = false
    }

    var draftSelectedPackages by remember(selectedPackages) {
        mutableStateOf(selectedPackages.toSet())
    }

    var searchQuery by remember {
        mutableStateOf("")
    }

    // اپ‌های انتخاب‌شده همیشه بالاتر از بقیه قرار می‌گیرند
    val filteredApps = remember(
        installedApps,
        searchQuery,
        draftSelectedPackages
    ) {
        installedApps
            .filter {
                it.name.contains(searchQuery, ignoreCase = true) ||
                    it.packageName.contains(searchQuery, ignoreCase = true)
            }
            .sortedWith(
                compareByDescending<AppInfo> {
                    draftSelectedPackages.contains(it.packageName)
                }.thenBy {
                    it.name.lowercase()
                }
            )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp)
    ) {
        TextButton(onClick = onBack) {
            Text("← BACK")
        }

        Spacer(modifier = Modifier.height(12.dp))

        Text("ROUTING MODE", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = mode != "INCLUDE",
                onClick = { onModeChange("EXCLUDE") },
                label = { Text("BYPASS SELECTED") },
            )
            FilterChip(
                selected = mode == "INCLUDE",
                onClick = { onModeChange("INCLUDE") },
                label = { Text("ONLY SELECTED") },
            )
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("Search apps...") },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Filled.Search,
                    contentDescription = "Search"
                )
            },
            singleLine = true,
            shape = RoundedCornerShape(16.dp)
        )

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Installed Apps", fontWeight = FontWeight.SemiBold)

            TextButton(
                onClick = {
                    draftSelectedPackages = emptySet()
                }
            ) {
                Text("Clear Selection")
            }
        }

        HorizontalDivider()

        LazyColumn(
            modifier = Modifier.weight(1f)
        ) {
            if (appsLoading) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                }
            } else {
                items(
                    items = filteredApps,
                    key = { it.packageName }
                ) { app ->
                    val isSelected =
                        draftSelectedPackages.contains(app.packageName)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 72.dp)
                            .toggleable(
                                value = isSelected,
                                role = Role.Checkbox,
                                onValueChange = { checked ->
                                    draftSelectedPackages =
                                        if (checked) {
                                            draftSelectedPackages + app.packageName
                                        } else {
                                            draftSelectedPackages - app.packageName
                                        }
                                }
                            )
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        AndroidView(
                            factory = { viewContext ->
                                ImageView(viewContext).apply {
                                    scaleType = ImageView.ScaleType.FIT_CENTER
                                    setImageDrawable(app.icon)
                                }
                            },
                            modifier = Modifier.size(40.dp)
                        )

                        Spacer(modifier = Modifier.width(12.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                app.name,
                                fontWeight = FontWeight.Medium
                            )

                            Text(
                                app.packageName,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Checkbox(
                            checked = isSelected,
                            onCheckedChange = null
                        )
                    }

                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                }

                if (filteredApps.isEmpty()) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (searchQuery.isBlank()) {
                                    "No installed apps found"
                                } else {
                                    "No matching apps found"
                                },
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        Text(
            if (mode == "INCLUDE") {
                if (draftSelectedPackages.isEmpty()) {
                    "No apps selected: profile routing rules apply."
                } else {
                    "Only selected apps use VPN; all others bypass it."
                }
            } else {
                "Selected apps bypass VPN; all others use VPN."
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            color = MaterialTheme.colorScheme.primary,
            fontSize = 13.sp
        )

        Button(
            onClick = {
                onSelectionSave(draftSelectedPackages)
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text("SAVE SELECTION", fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
fun HomeScreen(
    darkMode: Boolean,
    onThemeChange: () -> Unit,
    systemProxyEnabled: Boolean,
    systemProxyAvailable: Boolean,
    onSystemProxyChange: (Boolean) -> Unit,
    onPerAppClick: () -> Unit,
    onDiagnosticsClick: () -> Unit,
    message: String,
    vpnStatus: String,
    downloadSpeed: Long,
    uploadSpeed: Long,
    totalUsage: Long,
    connectionDuration: Long,
    onConnectClick: () -> Unit
) {
    val accent = Color(0xFF55D6BE)
    val cardColor = MaterialTheme.colorScheme.surfaceVariant

    val statusText = when (vpnStatus) {
        GoatVpnService.STATUS_STARTING -> "CONNECTING"
        GoatVpnService.STATUS_CORE_RUNNING -> "CONNECTED"
        GoatVpnService.STATUS_STOPPING -> "DISCONNECTING"
        GoatVpnService.STATUS_STOP_FAILED -> "DISCONNECT FAILED"
        GoatVpnService.STATUS_FAILED -> "CONNECTION FAILED"
        else -> "DISCONNECTED"
    }

    val statusColor = when (vpnStatus) {
        GoatVpnService.STATUS_STARTING,
        GoatVpnService.STATUS_STOPPING -> Color(0xFFFFB74D)
        GoatVpnService.STATUS_CORE_RUNNING -> Color(0xFF35C98A)
        GoatVpnService.STATUS_FAILED,
        GoatVpnService.STATUS_STOP_FAILED -> Color(0xFFE85D5D)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val protectionText = when (vpnStatus) {
        GoatVpnService.STATUS_STARTING -> "Preparing VPN connection..."
        GoatVpnService.STATUS_CORE_RUNNING -> "Your connection is protected"
        GoatVpnService.STATUS_STOPPING -> "Safely shutting down VPN..."
        GoatVpnService.STATUS_STOP_FAILED -> "VPN shutdown was not confirmed"
        GoatVpnService.STATUS_FAILED -> "VPN connection failed"
        else -> "Your connection is not protected"
    }

    val isConnecting = vpnStatus == GoatVpnService.STATUS_STARTING
    val isConnected = vpnStatus == GoatVpnService.STATUS_CORE_RUNNING

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 22.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Shield,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(30.dp)
                )

                Spacer(modifier = Modifier.width(9.dp))

                Text(
                    "GoatVPN",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onThemeChange) {
                    Icon(
                        imageVector = if (darkMode) {
                            Icons.Filled.LightMode
                        } else {
                            Icons.Filled.DarkMode
                        },
                        contentDescription = "Change theme",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }

                TextButton(onClick = onDiagnosticsClick) {
                    Text("LOGS")
                }

                Button(
                    onClick = onPerAppClick,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text("PER-APP")
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = cardColor),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("SYSTEM HTTP PROXY", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    Text(
                        if (systemProxyAvailable) {
                            "Use the active profile's HTTP proxy for Android system apps. Reconnect to apply."
                        } else {
                            "Requires Android 10 or later."
                        },
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = systemProxyEnabled,
                    onCheckedChange = onSystemProxyChange,
                    enabled = systemProxyAvailable,
                )
            }
        }

        Spacer(modifier = Modifier.height(24.dp))

        Text(
            "YOUR CONNECTION",
            fontSize = 12.sp,
            letterSpacing = 2.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(12.dp))

        Box(
            modifier = Modifier.size(210.dp),
            contentAlignment = Alignment.Center
        ) {
            if (isConnecting) {
                val transition = rememberInfiniteTransition(label = "connecting-ring")
                val rotation by transition.animateFloat(
                    initialValue = 0f,
                    targetValue = 360f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(
                            durationMillis = 1100,
                            easing = LinearEasing
                        )
                    ),
                    label = "connecting-rotation"
                )

                Canvas(modifier = Modifier.fillMaxSize()) {
                    val strokeWidth = 4.dp.toPx()
                    drawArc(
                        color = Color(0xFFFFB74D),
                        startAngle = rotation,
                        sweepAngle = 95f,
                        useCenter = false,
                        topLeft = Offset(strokeWidth / 2f, strokeWidth / 2f),
                        size = androidx.compose.ui.geometry.Size(
                            size.width - strokeWidth,
                            size.height - strokeWidth
                        ),
                        style = Stroke(
                            width = strokeWidth,
                            cap = StrokeCap.Round
                        )
                    )
                }
            } else {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val strokeWidth = 3.dp.toPx()
                    drawCircle(
                        color = statusColor.copy(alpha = 0.28f),
                        style = Stroke(width = strokeWidth)
                    )
                }
            }

            Box(
                modifier = Modifier
                    .size(166.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            isConnected -> Color(0xFF168B62)
                            isConnecting -> Color(0xFFB97822)
                            vpnStatus == GoatVpnService.STATUS_FAILED ->
                                Color(0xFFB83D48)
                            else -> Color(0xFF536477)
                        }
                    )
                    .clickable(onClick = onConnectClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.PowerSettingsNew,
                    contentDescription = if (
                        isConnected ||
                        vpnStatus == GoatVpnService.STATUS_STARTING ||
                        vpnStatus == GoatVpnService.STATUS_FAILED ||
                        vpnStatus == GoatVpnService.STATUS_STOPPING ||
                        vpnStatus == GoatVpnService.STATUS_STOP_FAILED
                    ) {
                        "Disconnect VPN"
                    } else {
                        "Connect VPN"
                    },
                    modifier = Modifier.size(66.dp),
                    tint = Color.White
                )
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        Text(
            statusText,
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = statusColor
        )

        Spacer(modifier = Modifier.height(5.dp))

        Text(
            protectionText,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (message.isNotEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                message,
                color = if (
                    message.contains("failed", ignoreCase = true) ||
                    message.contains("denied", ignoreCase = true)
                ) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                },
                fontSize = 12.sp
            )
        }

        Spacer(modifier = Modifier.height(28.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "CONNECTION DETAILS",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Spacer(modifier = Modifier.height(13.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            InfoCard(
                Icons.Filled.Download,
                "DOWNLOAD",
                "${"%.1f".format(downloadSpeed / 1024.0)} KB/s",
                cardColor,
                accent,
                Modifier.weight(1f)
            )

            InfoCard(
                Icons.Filled.Upload,
                "UPLOAD",
                "${"%.1f".format(uploadSpeed / 1024.0)} KB/s",
                cardColor,
                accent,
                Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            InfoCard(
                Icons.Filled.DataUsage,
                "DATA USAGE",
                "${"%.2f".format(totalUsage / (1024.0 * 1024.0))} MB",
                cardColor,
                accent,
                Modifier.weight(1f)
            )

            InfoCard(
                Icons.Filled.Timer,
                "DURATION",
                String.format(
                    "%02d:%02d:%02d",
                    connectionDuration / 3600,
                    (connectionDuration % 3600) / 60,
                    connectionDuration % 60
                ),
                cardColor,
                accent,
                Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.weight(1f))

        Text(
            "GOATVPN  •  VERSION ${BuildConfig.VERSION_NAME}",
            fontSize = 10.sp,
            letterSpacing = 1.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
fun InfoCard(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    value: String,
    cardColor: Color,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.height(112.dp),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = cardColor
        ),
        elevation = CardDefaults.cardElevation(
            defaultElevation = 2.dp
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(19.dp)
                )

                Spacer(modifier = Modifier.width(7.dp))

                Text(
                    title,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text(
                value,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}
